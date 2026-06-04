package com.filesearch;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.function.Predicate;

/**
 * {@code SearchWorker} is the core unit of concurrent work in the file-search
 * utility.  Each instance is responsible for scanning <em>one</em> directory,
 * matching files against a caller-supplied {@link Predicate}, and delegating
 * newly discovered sub-directories to the shared {@link ExecutorService} as fresh
 * tasks — enabling true parallel directory traversal.
 *
 * <h2>Concurrency design</h2>
 * <ul>
 *   <li>Implements {@link Runnable}, not {@link Thread}, so instances are managed
 *       by a thread pool ({@code ExecutorService}) rather than raw, unbounded
 *       threads.</li>
 *   <li>When a sub-directory is encountered, a new {@code SearchWorker} is
 *       submitted to the <em>same</em> executor pool.  The pool's fixed-size
 *       thread queue absorbs the tasks and executes them as threads become free.
 *       This achieves concurrent directory scanning without ever spawning
 *       unlimited threads.</li>
 *   <li>All results and metrics are written to a {@link ResultCollector} which
 *       uses lock-free data structures, so no explicit synchronisation is needed
 *       in this class.</li>
 * </ul>
 *
 * <h2>Task lifecycle</h2>
 * <p>The {@link ResultCollector#taskSubmitted()} method is called <em>before</em>
 * each new worker is submitted, and {@link ResultCollector#taskCompleted()} is
 * called in the worker's {@code finally} block.  This allows the main thread to
 * wait for all work to finish <em>before</em> shutting down the executor,
 * eliminating the race condition that would occur if {@code executor.shutdown()}
 * were called immediately after submitting the root task.</p>
 *
 * <h2>Symlink loop protection</h2>
 * <p>Before scanning a directory, the worker resolves its real (canonical) path
 * via {@link Path#toRealPath()} and checks it against the shared
 * {@link ResultCollector#tryVisit(Path)} set.  Circular symbolic links are
 * detected and skipped, preventing infinite recursion and {@code OutOfMemoryError}.
 * </p>
 *
 * <h2>NIO.2 usage</h2>
 * <p>This class uses {@link java.nio.file.Files#newDirectoryStream(Path)} instead
 * of the legacy {@link java.io.File#listFiles()} API.  NIO.2 provides better error
 * reporting, symlink awareness, and avoids allocating a full {@code File[]} array
 * for each directory listing.</p>
 *
 * @author  Senior Java Engineer
 * @version 2.0
 */
public class SearchWorker implements Runnable {

    // -----------------------------------------------------------------------
    // Fields
    // -----------------------------------------------------------------------

    /** The directory this worker is responsible for scanning. */
    private final Path directory;

    /**
     * Predicate that tests whether a file name matches the user's search criteria.
     * Created once by {@link FileSearcher} and shared (immutably) across all
     * workers in a session.
     */
    private final Predicate<String> fileNameMatcher;

    /**
     * Shared, thread-safe collector where matched file paths are deposited and
     * execution metrics are tracked.
     */
    private final ResultCollector collector;

    /**
     * Reference to the application-wide thread pool.  Sub-directory tasks are
     * submitted here rather than creating new raw {@link Thread} objects, which
     * keeps the total number of live threads bounded by the pool size.
     */
    private final ExecutorService executor;

    // -----------------------------------------------------------------------
    // Constructor
    // -----------------------------------------------------------------------

    /**
     * Constructs a {@code SearchWorker} ready to scan the given directory.
     *
     * @param directory       the starting directory for this worker's scan
     * @param fileNameMatcher predicate that returns {@code true} for file names
     *                        that match the user's search criteria
     * @param collector       shared, thread-safe result/metrics store
     * @param executor        the application-wide thread pool used to dispatch
     *                        sub-directory tasks
     * @throws NullPointerException if any argument is {@code null}
     */
    public SearchWorker(Path directory,
                        Predicate<String> fileNameMatcher,
                        ResultCollector collector,
                        ExecutorService executor) {
        this.directory       = Objects.requireNonNull(directory, "directory must not be null");
        this.fileNameMatcher = Objects.requireNonNull(fileNameMatcher, "fileNameMatcher must not be null");
        this.collector       = Objects.requireNonNull(collector, "collector must not be null");
        this.executor        = Objects.requireNonNull(executor, "executor must not be null");
    }

    // -----------------------------------------------------------------------
    // Runnable implementation
    // -----------------------------------------------------------------------

    /**
     * Entry point invoked by the thread pool.  Registers this thread with the
     * metrics collector and then starts the recursive scan.
     *
     * <p>Any unexpected {@link RuntimeException} is caught at this level so that
     * a misbehaving worker never silently kills a pool thread and starves the
     * executor.  The {@code finally} block always calls
     * {@link ResultCollector#taskCompleted()} to keep the pending-task count
     * accurate.</p>
     */
    @Override
    public void run() {
        // Register that this thread is participating — used for the metrics summary.
        collector.registerThread();

        try {
            scanDirectory(directory);
        } catch (Exception e) {
            // Top-level safety net: log and swallow so the pool thread survives.
            if (!collector.isQuiet()) {
                System.err.printf("[ERROR] Unexpected error while scanning '%s': %s%n",
                        directory, e.getMessage());
            }
            collector.incrementWarningCount();
        } finally {
            // CRITICAL: always signal completion so the main thread's
            // awaitCompletion() does not block forever.
            collector.taskCompleted();
        }
    }

    // -----------------------------------------------------------------------
    // Core scanning logic
    // -----------------------------------------------------------------------

    /**
     * Scans {@code dir} for files matching the search predicate.
     *
     * <h3>Symlink loop protection</h3>
     * <p>The directory's real (canonical) path is resolved via
     * {@link Path#toRealPath()}.  If the resolved path has already been visited
     * (tracked by {@link ResultCollector#tryVisit(Path)}), the scan returns
     * immediately — breaking any circular symlink chain.</p>
     *
     * <h3>Concurrency strategy</h3>
     * <p>For every <em>sub-directory</em> found inside {@code dir}, this method
     * calls {@link ResultCollector#taskSubmitted()} and then submits a new
     * {@code SearchWorker} to the shared executor pool.  If the submission fails
     * (e.g. the pool is shutting down), {@link ResultCollector#taskCompleted()} is
     * called immediately to roll back the pending count.</p>
     *
     * <h3>Exception handling</h3>
     * <p>Protected folders may throw {@link AccessDeniedException},
     * {@link SecurityException}, or general {@link IOException} when listed.
     * These are caught individually and optionally logged to {@code stderr};
     * the scan continues with the remaining entries.</p>
     *
     * @param dir the directory to scan
     */
    private void scanDirectory(Path dir) {

        // ── Symlink loop protection ──────────────────────────────────────────
        Path realPath;
        try {
            realPath = dir.toRealPath();
        } catch (IOException e) {
            // Broken symlink or inaccessible path
            if (!collector.isQuiet()) {
                System.err.printf("[WARN] Cannot resolve real path — skipping: %s (%s)%n",
                        dir, e.getMessage());
            }
            collector.incrementWarningCount();
            return;
        }

        if (!collector.tryVisit(realPath)) {
            // Already visited — symlink loop detected
            return;
        }

        collector.incrementDirectoriesScanned();

        // ── List directory contents via NIO.2 ────────────────────────────────
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path entry : stream) {
                processEntry(entry);
            }
        } catch (AccessDeniedException ade) {
            if (!collector.isQuiet()) {
                System.err.printf("[WARN] Access denied — skipping directory: %s%n", dir);
            }
            collector.incrementWarningCount();
        } catch (IOException ioe) {
            if (!collector.isQuiet()) {
                System.err.printf("[WARN] Cannot list directory: %s (%s)%n",
                        dir, ioe.getMessage());
            }
            collector.incrementWarningCount();
        } catch (SecurityException se) {
            if (!collector.isQuiet()) {
                System.err.printf("[WARN] SecurityException — skipping restricted path: %s (%s)%n",
                        dir, se.getMessage());
            }
            collector.incrementWarningCount();
        }
    }

    /**
     * Processes a single directory entry: submits sub-directories as new tasks
     * and tests regular files against the search predicate.
     *
     * @param entry the directory entry to process
     */
    private void processEntry(Path entry) {
        try {
            if (Files.isDirectory(entry)) {
                // ── CONCURRENCY POINT ────────────────────────────────────────
                // Submit a new SearchWorker for this sub-directory.  The pool
                // scheduler assigns it to an available thread, so multiple
                // sub-trees are scanned in parallel.
                //
                // taskSubmitted() MUST be called BEFORE executor.submit() to
                // avoid a race where the main thread's awaitCompletion() sees
                // zero pending tasks before the child is enqueued.
                // ─────────────────────────────────────────────────────────────
                collector.taskSubmitted();
                try {
                    executor.submit(new SearchWorker(
                            entry, fileNameMatcher, collector, executor));
                } catch (Exception e) {
                    // submit() threw (e.g. RejectedExecutionException during
                    // shutdown).  Roll back the pending count.
                    collector.taskCompleted();
                    if (!collector.isQuiet()) {
                        System.err.printf("[WARN] Could not submit task for '%s': %s%n",
                                entry, e.getMessage());
                    }
                    collector.incrementWarningCount();
                }

            } else if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                // ── FILE MATCHING ────────────────────────────────────────────
                Path fileNamePath = entry.getFileName();
                if (fileNamePath != null) {
                    String fileName = fileNamePath.toString();
                    if (fileNameMatcher.test(fileName)) {
                        collector.addResult(entry.toAbsolutePath().toString());
                    }
                }
            }
            // Symlinks to files, device nodes, pipes, etc. are ignored.
        } catch (SecurityException se) {
            if (!collector.isQuiet()) {
                System.err.printf("[WARN] SecurityException on '%s': %s%n",
                        entry, se.getMessage());
            }
            collector.incrementWarningCount();
        } catch (Exception e) {
            if (!collector.isQuiet()) {
                System.err.printf("[WARN] Could not access '%s': %s%n",
                        entry, e.getMessage());
            }
            collector.incrementWarningCount();
        }
    }
}
