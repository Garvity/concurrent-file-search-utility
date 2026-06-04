package com.filesearch;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@code ResultCollector} is a thread-safe container that accumulates the absolute
 * paths of every file matched during a concurrent directory scan.  It also tracks
 * execution metrics (timing, unique thread utilisation, directories scanned, and
 * warning count) so the caller can print a performance summary once the search
 * completes.
 *
 * <p><strong>Thread safety:</strong> all mutable state is stored inside lock-free
 * concurrent data structures ({@link ConcurrentLinkedQueue},
 * {@link ConcurrentHashMap}-backed sets) or managed through
 * {@link AtomicInteger} / {@link AtomicLong} fields, so no {@code synchronized}
 * keyword is required on the hot path and there is no risk of deadlock.</p>
 *
 * <h2>Task lifecycle coordination</h2>
 * <p>This class also serves as the <em>completion barrier</em> for the concurrent
 * search.  Every task that is submitted to the executor must first call
 * {@link #taskSubmitted()}, and every task must call {@link #taskCompleted()} in its
 * {@code finally} block.  When the pending-task count drops to zero the main thread
 * (blocked in {@link #awaitCompletion(long, TimeUnit)}) is woken up.  This avoids
 * the race condition that would occur if the executor were shut down immediately
 * after submitting the root task.</p>
 *
 * <h2>Typical lifecycle</h2>
 * <ol>
 *   <li>Create one {@code ResultCollector} before submitting any search tasks.</li>
 *   <li>Call {@link #startTimer()} and then {@link #taskSubmitted()} + submit the
 *       root {@link SearchWorker}.</li>
 *   <li>Workers call {@link #addResult(String)} for every match, and
 *       {@link #taskSubmitted()} / {@link #taskCompleted()} for child tasks.</li>
 *   <li>The main thread calls {@link #awaitCompletion(long, TimeUnit)} which blocks
 *       until all tasks finish (or the timeout elapses).</li>
 *   <li>Call {@link #stopTimer()} and then read results and metrics.</li>
 * </ol>
 *
 * @author  Senior Java Engineer
 * @version 2.0
 */
public class ResultCollector {

    // -----------------------------------------------------------------------
    // Result storage
    // -----------------------------------------------------------------------

    /**
     * Lock-free, thread-safe queue that holds the absolute path of every matched
     * file.  {@link ConcurrentLinkedQueue} uses a non-blocking CAS algorithm
     * internally, which means multiple worker threads can call {@link #addResult}
     * simultaneously without contending on a lock.
     */
    private final ConcurrentLinkedQueue<String> results = new ConcurrentLinkedQueue<>();

    /**
     * Convenience counter that mirrors {@code results.size()} but is O(1).
     * {@code ConcurrentLinkedQueue.size()} traverses the whole queue, so we
     * maintain our own counter via {@link AtomicLong} for performance.
     */
    private final AtomicLong resultCount = new AtomicLong(0);

    // -----------------------------------------------------------------------
    // Task lifecycle tracking (fixes shutdown race condition)
    // -----------------------------------------------------------------------

    /**
     * Number of tasks that have been submitted but have not yet completed.
     * Incremented <em>before</em> {@code executor.submit()} and decremented in the
     * worker's {@code finally} block.  When this reaches zero, all work is done
     * and {@link #awaitCompletion} is woken up.
     */
    private final AtomicInteger pendingTasks = new AtomicInteger(0);

    /** Monitor used by {@link #awaitCompletion} to sleep/wake. */
    private final Object completionLock = new Object();

    // -----------------------------------------------------------------------
    // Metrics
    // -----------------------------------------------------------------------

    /**
     * Wall-clock start time captured in {@link #startTimer()}.  Written exactly
     * once before any worker starts and read after all workers finish.
     */
    private volatile long startTimeMs;

    /**
     * Wall-clock finish time captured in {@link #stopTimer()}.  {@code volatile}
     * guarantees the write is visible to the main thread.
     */
    private volatile long endTimeMs;

    /**
     * Set of unique thread IDs that have executed at least one search task.
     * Unlike a simple counter, this correctly reports the number of <em>distinct
     * threads</em> used — not the total number of tasks dispatched.
     */
    private final Set<Long> threadIds = ConcurrentHashMap.newKeySet();

    /**
     * Set of real (canonical) paths that have already been scanned.  Used to
     * prevent infinite loops caused by circular symbolic links.
     */
    private final Set<Path> visitedPaths = ConcurrentHashMap.newKeySet();

    /** Number of directories that have been fully scanned. */
    private final AtomicLong directoriesScanned = new AtomicLong(0);

    /** Number of warnings emitted (permission errors, broken symlinks, etc.). */
    private final AtomicLong warningCount = new AtomicLong(0);

    /** Whether to suppress warning output on stderr. */
    private volatile boolean quiet;

    // -----------------------------------------------------------------------
    // Public API – used by workers
    // -----------------------------------------------------------------------

    /**
     * Appends the absolute path of a matching file to the result set.
     * Safe to call from any number of threads simultaneously.
     *
     * @param absolutePath the absolute path of the discovered file;
     *                     must not be {@code null}
     */
    public void addResult(String absolutePath) {
        results.offer(absolutePath);
        resultCount.incrementAndGet();
    }

    /**
     * Registers the calling thread as a participant in the scan.  Each
     * {@link SearchWorker} calls this once at the start of its {@code run()}
     * method so we know how many <em>distinct</em> pool threads were utilised.
     */
    public void registerThread() {
        threadIds.add(Thread.currentThread().getId());
    }

    /**
     * Attempts to mark a real (canonical) directory path as visited.
     *
     * @param realPath the result of {@code Path.toRealPath()} for a directory
     * @return {@code true} if the path was newly added (first visit);
     *         {@code false} if already visited (i.e. a symlink loop)
     */
    public boolean tryVisit(Path realPath) {
        return visitedPaths.add(realPath);
    }

    /** Increments the count of fully scanned directories (for progress). */
    public void incrementDirectoriesScanned() {
        directoriesScanned.incrementAndGet();
    }

    /** Increments the warning counter (for the summary). */
    public void incrementWarningCount() {
        warningCount.incrementAndGet();
    }

    // -----------------------------------------------------------------------
    // Task lifecycle – shutdown coordination
    // -----------------------------------------------------------------------

    /**
     * Records that a new task is about to be submitted to the executor.
     * <strong>Must</strong> be called <em>before</em> {@code executor.submit()}.
     */
    public void taskSubmitted() {
        pendingTasks.incrementAndGet();
    }

    /**
     * Records that a task has finished (normally or exceptionally).
     * <strong>Must</strong> be called from the worker's {@code finally} block.
     * If this brings the pending count to zero, the main thread blocked in
     * {@link #awaitCompletion} is woken up.
     */
    public void taskCompleted() {
        if (pendingTasks.decrementAndGet() == 0) {
            synchronized (completionLock) {
                completionLock.notifyAll();
            }
        }
    }

    /**
     * Blocks the calling thread until all submitted tasks have completed or the
     * timeout elapses.  This replaces the racy pattern of calling
     * {@code executor.shutdown()} immediately after submitting the root task.
     *
     * @param timeout maximum time to wait
     * @param unit    time unit for {@code timeout}
     * @return {@code true} if all tasks completed; {@code false} if the timeout
     *         elapsed first
     * @throws InterruptedException if the calling thread is interrupted
     */
    public boolean awaitCompletion(long timeout, TimeUnit unit)
            throws InterruptedException {

        long deadlineNanos = System.nanoTime() + unit.toNanos(timeout);

        synchronized (completionLock) {
            while (pendingTasks.get() > 0) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    return false;
                }
                long remainingMs = remainingNanos / 1_000_000;
                if (remainingMs > 0) {
                    completionLock.wait(remainingMs);
                } else {
                    // Sub-millisecond remainder — treat as expired
                    return pendingTasks.get() == 0;
                }
            }
        }
        return true;
    }

    // -----------------------------------------------------------------------
    // Timer controls – called by FileSearcher (main thread only)
    // -----------------------------------------------------------------------

    /**
     * Records the wall-clock time at which the search begins.  Must be called
     * <em>before</em> the first worker is submitted to the executor.
     */
    public void startTimer() {
        startTimeMs = System.currentTimeMillis();
    }

    /**
     * Records the wall-clock time at which the search ends.  Must be called
     * <em>after</em> all workers have finished.
     */
    public void stopTimer() {
        endTimeMs = System.currentTimeMillis();
    }

    // -----------------------------------------------------------------------
    // Quiet mode
    // -----------------------------------------------------------------------

    /**
     * Enables or disables quiet mode.  When quiet, workers should suppress
     * warning output on {@code stderr}.
     *
     * @param quiet {@code true} to suppress warnings
     */
    public void setQuiet(boolean quiet) {
        this.quiet = quiet;
    }

    /**
     * @return {@code true} if warning output should be suppressed
     */
    public boolean isQuiet() {
        return quiet;
    }

    // -----------------------------------------------------------------------
    // Accessors – called by FileSearcher after search completes
    // -----------------------------------------------------------------------

    /**
     * Returns an <em>unmodifiable</em> view of all matched file paths.  Iteration
     * order reflects the order in which files were discovered (thread-scheduling
     * dependent).
     *
     * @return an unmodifiable {@link Collection} of absolute file paths; never
     *         {@code null}
     */
    public Collection<String> getResults() {
        return Collections.unmodifiableCollection(results);
    }

    /**
     * Returns a sorted (alphabetical) snapshot of all matched file paths.
     *
     * @return an unmodifiable, sorted {@link List} of absolute file paths
     */
    public List<String> getSortedResults() {
        List<String> sorted = new ArrayList<>(results);
        Collections.sort(sorted);
        return Collections.unmodifiableList(sorted);
    }

    /**
     * Returns the total number of files found.  O(1).
     *
     * @return number of matched files
     */
    public long getResultCount() {
        return resultCount.get();
    }

    /**
     * Returns the elapsed wall-clock time of the search in milliseconds.
     * Valid only after {@link #stopTimer()} has been called.
     *
     * @return elapsed time in milliseconds
     */
    public long getElapsedTimeMs() {
        return endTimeMs - startTimeMs;
    }

    /**
     * Returns the number of <em>unique</em> worker threads that actually executed
     * search tasks — not the total task count.
     *
     * @return distinct thread count
     */
    public int getThreadCount() {
        return threadIds.size();
    }

    /**
     * Returns the number of directories that have been fully scanned.
     *
     * @return directories scanned
     */
    public long getDirectoriesScanned() {
        return directoriesScanned.get();
    }

    /**
     * Returns the total number of warnings emitted during the scan.
     *
     * @return warning count
     */
    public long getWarningCount() {
        return warningCount.get();
    }
}
