package com.filesearch;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Scanner;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * {@code FileSearcher} is the entry point of the <strong>Multithreaded File Search
 * Utility</strong>.  It supports both an interactive CLI and non-interactive
 * command-line argument mode.  The search is executed concurrently across multiple
 * threads managed by a fixed-size {@link ExecutorService} thread pool.
 *
 * <h2>Application flow</h2>
 * <ol>
 *   <li>Parse optional CLI arguments ({@code --dir}, {@code --term},
 *       {@code --threads}, {@code --quiet}, {@code --regex}).</li>
 *   <li>If both {@code --dir} and {@code --term} are provided, run a single
 *       non-interactive search.  Otherwise, enter the interactive loop.</li>
 *   <li>A {@link ResultCollector} is created to accumulate results and metrics.</li>
 *   <li>A fixed thread pool is created; its size defaults to the number of
 *       available CPU cores.</li>
 *   <li>A {@link SearchWorker} is submitted for the root directory.  As it
 *       discovers sub-directories, it submits additional workers to the same pool.
 *       {@link ResultCollector#taskSubmitted()} / {@link ResultCollector#taskCompleted()}
 *       are used to track in-flight work, and the main thread waits via
 *       {@link ResultCollector#awaitCompletion(long, TimeUnit)} <em>before</em>
 *       shutting down the executor — eliminating the race condition that would
 *       occur if {@code shutdown()} were called immediately.</li>
 *   <li>A background progress reporter prints periodic status updates for long
 *       scans.</li>
 *   <li>Results are printed in sorted (alphabetical) order.</li>
 * </ol>
 *
 * <h2>Search term formats</h2>
 * <ul>
 *   <li>{@code *.java}  — glob extension: all files ending in {@code .java}</li>
 *   <li>{@code .txt}    — plain extension: all files ending in {@code .txt}</li>
 *   <li>{@code report}  — substring: any file whose name contains "report"
 *       (case-insensitive)</li>
 *   <li>{@code test_*}  — glob with wildcard: names starting with "test_"</li>
 *   <li>{@code --regex report_\d{4}\.pdf} — full regex mode</li>
 * </ul>
 *
 * @author  Senior Java Engineer
 * @version 2.0
 */
public class FileSearcher {

    // -----------------------------------------------------------------------
    // Constants
    // -----------------------------------------------------------------------

    /**
     * Maximum time (in seconds) the main thread will wait for all tasks to
     * finish before declaring the search timed-out.
     */
    private static final long EXECUTOR_TIMEOUT_SECONDS = 600L; // 10 minutes

    /**
     * Default number of threads in the fixed pool.  Equals the number of
     * available logical CPU cores.
     */
    private static final int DEFAULT_THREAD_POOL_SIZE =
            Runtime.getRuntime().availableProcessors();

    /** Interval (in seconds) between progress reports on long-running scans. */
    private static final int PROGRESS_INTERVAL_SECONDS = 3;

    /** Seconds to wait for pool threads to exit after shutdown. */
    private static final int POOL_CLEANUP_SECONDS = 5;

    // -----------------------------------------------------------------------
    // Entry point
    // -----------------------------------------------------------------------

    /**
     * Application entry point.
     *
     * @param args command-line arguments:
     *             {@code --dir PATH}, {@code --term PATTERN},
     *             {@code --threads N}, {@code --quiet}, {@code --regex},
     *             {@code --help}
     */
    public static void main(String[] args) {

        // ── Parse CLI arguments ──────────────────────────────────────────────
        String argDir   = null;
        String argTerm  = null;
        int threadPoolSize = DEFAULT_THREAD_POOL_SIZE;
        boolean quiet   = false;
        boolean regex   = false;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--dir":  case "-d":
                    if (++i < args.length) argDir = args[i];
                    break;
                case "--term": case "-t":
                    if (++i < args.length) argTerm = args[i];
                    break;
                case "--threads":
                    if (++i < args.length) {
                        try {
                            threadPoolSize = Integer.parseInt(args[i]);
                            if (threadPoolSize < 1) {
                                System.err.println("[ERROR] --threads must be >= 1. Using default.");
                                threadPoolSize = DEFAULT_THREAD_POOL_SIZE;
                            }
                        } catch (NumberFormatException e) {
                            System.err.println("[ERROR] Invalid --threads value. Using default.");
                            threadPoolSize = DEFAULT_THREAD_POOL_SIZE;
                        }
                    }
                    break;
                case "--quiet": case "-q":
                    quiet = true;
                    break;
                case "--regex": case "-r":
                    regex = true;
                    break;
                case "--help": case "-h":
                    printUsage();
                    return;
                default:
                    System.err.printf("[WARN] Unknown argument: %s (ignored)%n", args[i]);
                    break;
            }
        }

        printBanner(threadPoolSize);

        // ── Non-interactive mode ─────────────────────────────────────────────
        if (argDir != null && argTerm != null) {
            Path dir = Paths.get(argDir);
            String validationError = validateDirectory(dir);
            if (validationError != null) {
                System.err.println(validationError);
                System.exit(1);
            }
            runSearchSession(dir, argTerm, threadPoolSize, quiet, regex);
            System.out.println("\nGoodbye!");
            return;
        }

        // ── Interactive mode ─────────────────────────────────────────────────
        try (Scanner scanner = new Scanner(System.in)) {
            boolean continueSearching = true;

            while (continueSearching) {
                Path dir = promptForDirectory(scanner);
                String searchTerm = promptForSearchTerm(scanner);
                runSearchSession(dir, searchTerm, threadPoolSize, quiet, regex);
                continueSearching = askForAnotherSearch(scanner);
            }
        }

        System.out.println("\nGoodbye!");
    }

    // -----------------------------------------------------------------------
    // Session lifecycle
    // -----------------------------------------------------------------------

    /**
     * Runs one complete search session: creates the collector, thread pool, and
     * matcher, submits the root task, waits for completion with periodic progress
     * updates, and prints the sorted results and metrics.
     *
     * @param rootDirectory  validated starting directory
     * @param searchTerm     the raw search term / pattern
     * @param threadPoolSize number of threads in the fixed pool
     * @param quiet          if {@code true}, suppress warning output
     * @param regex          if {@code true}, treat the search term as a regex
     */
    private static void runSearchSession(Path rootDirectory,
                                         String searchTerm,
                                         int threadPoolSize,
                                         boolean quiet,
                                         boolean regex) {

        // ── 1. Create the file-name matcher ──────────────────────────────────
        Predicate<String> matcher;
        try {
            matcher = createMatcher(searchTerm, regex);
        } catch (PatternSyntaxException e) {
            System.err.printf("[ERROR] Invalid regex pattern: %s%n", e.getMessage());
            return;
        }

        System.out.printf("%nStarting search for \"%s\" in \"%s\" using %d threads…%n%n",
                searchTerm, rootDirectory.toAbsolutePath(), threadPoolSize);

        // ── 2. Initialise shared state ───────────────────────────────────────
        ResultCollector collector = new ResultCollector();
        collector.setQuiet(quiet);

        // ── 3. Create the thread pool ────────────────────────────────────────
        ExecutorService executor = Executors.newFixedThreadPool(threadPoolSize);

        // ── 4. Start progress reporter (daemon, prints every N seconds) ──────
        ScheduledExecutorService progressReporter = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "progress-reporter");
            t.setDaemon(true);
            return t;
        });
        ScheduledFuture<?> progressTask = progressReporter.scheduleAtFixedRate(
                () -> System.out.printf("  [Progress] %,d directories scanned, %,d files found so far…%n",
                        collector.getDirectoriesScanned(), collector.getResultCount()),
                PROGRESS_INTERVAL_SECONDS, PROGRESS_INTERVAL_SECONDS, TimeUnit.SECONDS);

        // ── 5. Start timing and submit the root task ─────────────────────────
        collector.startTimer();

        // CRITICAL: call taskSubmitted() BEFORE executor.submit() so the pending
        // count is always >= 1 while work exists.  The worker's finally block
        // will call taskCompleted() to decrement.
        collector.taskSubmitted();
        executor.submit(new SearchWorker(rootDirectory, matcher, collector, executor));

        // ── 6. Wait for ALL tasks to complete ────────────────────────────────
        // Unlike the old code that called executor.shutdown() immediately (which
        // could reject child tasks), we now wait for the pending count to reach
        // zero — meaning every worker has finished and no more children will be
        // submitted.
        try {
            boolean finished = collector.awaitCompletion(
                    EXECUTOR_TIMEOUT_SECONDS, TimeUnit.SECONDS);

            if (!finished) {
                System.err.printf("%n[WARN] Search timed out after %d seconds. "
                        + "Results may be incomplete.%n", EXECUTOR_TIMEOUT_SECONDS);
            }

        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            System.err.println("[ERROR] Search interrupted.");
        }

        // ── 7. Shut down the executor cleanly ────────────────────────────────
        executor.shutdown();
        try {
            if (!executor.awaitTermination(POOL_CLEANUP_SECONDS, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }

        // ── 8. Stop progress reporter and timer ──────────────────────────────
        progressTask.cancel(true);
        progressReporter.shutdownNow();
        collector.stopTimer();

        // ── 9. Print results and performance summary ─────────────────────────
        printResults(collector, searchTerm, rootDirectory.toAbsolutePath().toString());
    }

    // -----------------------------------------------------------------------
    // Matcher factory
    // -----------------------------------------------------------------------

    /**
     * Creates a case-insensitive {@link Predicate} that tests file names against
     * the user's search term.
     *
     * <p>Rules (all comparisons are case-insensitive):</p>
     * <ul>
     *   <li><strong>Regex mode</strong> ({@code regex == true}): the term is
     *       compiled as a {@link Pattern} and matched against the full file name.
     *   </li>
     *   <li><strong>{@code *.ext}</strong>: glob-style extension match — file name
     *       must end with {@code .ext}.</li>
     *   <li><strong>{@code .ext}</strong>: plain extension match — file name must
     *       end with {@code .ext}.</li>
     *   <li><strong>Contains {@code *} or {@code ?}</strong>: simple glob —
     *       converted to a regex internally ({@code *} → {@code .*},
     *       {@code ?} → {@code .}).</li>
     *   <li><strong>Otherwise</strong>: substring/exact match — file name must
     *       contain the term.</li>
     * </ul>
     *
     * @param searchTerm the raw search term entered by the user
     * @param regex      if {@code true}, treat the term as a regex
     * @return a case-insensitive predicate for matching file names
     * @throws PatternSyntaxException if regex mode is enabled and the pattern is
     *                                invalid
     */
    static Predicate<String> createMatcher(String searchTerm, boolean regex) {
        if (regex) {
            // Full regex mode
            Pattern pattern = Pattern.compile(searchTerm, Pattern.CASE_INSENSITIVE);
            return fileName -> pattern.matcher(fileName).find();
        }

        String lowerTerm = searchTerm.toLowerCase();

        if (lowerTerm.startsWith("*.")) {
            // Glob extension: *.java → match names ending in .java
            String ext = lowerTerm.substring(1); // ".java"
            return fileName -> fileName.toLowerCase().endsWith(ext);

        } else if (lowerTerm.startsWith(".")) {
            // Plain extension: .txt → match names ending in .txt
            return fileName -> fileName.toLowerCase().endsWith(lowerTerm);

        } else if (lowerTerm.contains("*") || lowerTerm.contains("?")) {
            // Simple glob with wildcards: convert to regex
            // Escape all regex-special chars except * and ?, then substitute
            StringBuilder sb = new StringBuilder("^");
            for (char c : lowerTerm.toCharArray()) {
                switch (c) {
                    case '*': sb.append(".*"); break;
                    case '?': sb.append('.');  break;
                    // Escape regex meta-characters
                    case '.': case '(': case ')': case '[': case ']':
                    case '{': case '}': case '\\': case '^': case '$':
                    case '|': case '+':
                        sb.append('\\').append(c);
                        break;
                    default:
                        sb.append(c);
                        break;
                }
            }
            sb.append("$");
            Pattern pattern = Pattern.compile(sb.toString(), Pattern.CASE_INSENSITIVE);
            return fileName -> pattern.matcher(fileName).matches();

        } else {
            // Substring / exact-name match
            return fileName -> fileName.toLowerCase().contains(lowerTerm);
        }
    }

    // -----------------------------------------------------------------------
    // CLI helpers
    // -----------------------------------------------------------------------

    /**
     * Validates that the given path is an existing, readable directory.
     *
     * @param dir the path to validate
     * @return an error message string, or {@code null} if the path is valid
     */
    private static String validateDirectory(Path dir) {
        if (!Files.exists(dir)) {
            return String.format("[ERROR] Path does not exist: %s", dir);
        }
        if (!Files.isDirectory(dir)) {
            return String.format("[ERROR] Path is not a directory: %s", dir);
        }
        if (!Files.isReadable(dir)) {
            return String.format("[ERROR] Directory is not readable (permission denied): %s", dir);
        }
        return null; // valid
    }

    /**
     * Prompts the user for a starting directory path, validates that it exists
     * and is a readable directory, and returns the corresponding {@link Path}.
     * Keeps prompting until valid input is provided.
     *
     * @param scanner the input scanner
     * @return a validated, readable directory {@link Path}
     */
    private static Path promptForDirectory(Scanner scanner) {
        while (true) {
            System.out.print("Enter root directory path to search: ");
            String input = scanner.nextLine().trim();

            if (input.isEmpty()) {
                System.out.println("[ERROR] Path cannot be empty. Please try again.");
                continue;
            }

            Path dir = Paths.get(input);
            String error = validateDirectory(dir);
            if (error != null) {
                System.out.println(error);
                continue;
            }

            return dir;
        }
    }

    /**
     * Prompts the user for a search term and validates that it is not blank.
     *
     * @param scanner the input scanner
     * @return the non-empty search term entered by the user
     */
    private static String promptForSearchTerm(Scanner scanner) {
        while (true) {
            System.out.print("Enter search term (e.g. report.pdf  |  .txt  |  *.java): ");
            String term = scanner.nextLine().trim();

            if (!term.isEmpty()) {
                return term;
            }

            System.out.println("[ERROR] Search term cannot be empty. Please try again.");
        }
    }

    /**
     * Asks the user whether they want to perform another search.
     *
     * @param scanner the input scanner
     * @return {@code true} if the user wants to search again; {@code false} to exit
     */
    private static boolean askForAnotherSearch(Scanner scanner) {
        System.out.print("\nWould you like to perform another search? (yes/no): ");
        String answer = scanner.nextLine().trim().toLowerCase();
        return answer.equals("yes") || answer.equals("y");
    }

    // -----------------------------------------------------------------------
    // Output helpers
    // -----------------------------------------------------------------------

    /**
     * Prints a friendly ASCII banner when the application starts.
     *
     * @param threadPoolSize the configured pool size to display
     */
    private static void printBanner(int threadPoolSize) {
        System.out.println("============================================================");
        System.out.println("     Multithreaded File Search Utility  –  v2.0");
        System.out.println("============================================================");
        System.out.printf("  Thread pool size : %d%n%n", threadPoolSize);
    }

    /**
     * Prints usage information for command-line arguments.
     */
    private static void printUsage() {
        System.out.println("Usage: java com.filesearch.FileSearcher [OPTIONS]");
        System.out.println();
        System.out.println("Options:");
        System.out.println("  -d, --dir PATH      Root directory to search");
        System.out.println("  -t, --term PATTERN   Search term or pattern");
        System.out.println("      --threads N      Number of worker threads (default: CPU cores)");
        System.out.println("  -q, --quiet          Suppress warning messages");
        System.out.println("  -r, --regex          Treat search term as a regex");
        System.out.println("  -h, --help           Show this help message");
        System.out.println();
        System.out.println("Search term formats:");
        System.out.println("  *.java               Glob extension match");
        System.out.println("  .txt                 Plain extension match");
        System.out.println("  report               Substring match (case-insensitive)");
        System.out.println("  test_*               Simple glob with wildcard");
        System.out.println("  --regex .*\\.log$     Full regex mode");
        System.out.println();
        System.out.println("Examples:");
        System.out.println("  java -cp out com.filesearch.FileSearcher");
        System.out.println("  java -cp out com.filesearch.FileSearcher --dir /home --term \"*.java\"");
        System.out.println("  java -cp out com.filesearch.FileSearcher -d /var/log -t .log -q --threads 16");
    }

    /**
     * Prints a sorted table of all matched file paths followed by a performance
     * summary (file count, elapsed time, thread count, directories scanned).
     *
     * @param collector  the fully populated result/metric store
     * @param searchTerm the term that was used for this search
     * @param rootPath   the root directory that was scanned
     */
    private static void printResults(ResultCollector collector,
                                     String searchTerm,
                                     String rootPath) {

        List<String> results = collector.getSortedResults();
        long count     = collector.getResultCount();
        long elapsedMs = collector.getElapsedTimeMs();
        int  threads   = collector.getThreadCount();
        long dirsScanned = collector.getDirectoriesScanned();
        long warnings  = collector.getWarningCount();

        System.out.println("------------------------------------------------------------");
        System.out.printf("  Search results for \"%s\" in \"%s\"%n%n", searchTerm, rootPath);

        if (results.isEmpty()) {
            System.out.println("  No files matched the search term.");
        } else {
            long index = 1;
            for (String path : results) {
                System.out.printf("  [%4d]  %s%n", index++, path);
            }
        }

        System.out.println();
        System.out.println("============================================================");
        System.out.printf("  %-30s %,d%n",    "Total files found :",        count);
        System.out.printf("  %-30s %,d%n",    "Directories scanned :",      dirsScanned);
        System.out.printf("  %-30s %,d ms%n", "Time elapsed :",             elapsedMs);
        System.out.printf("  %-30s %d%n",     "Worker threads utilised :",  threads);
        if (warnings > 0) {
            System.out.printf("  %-30s %,d%n", "Warnings :", warnings);
        }
        System.out.println("============================================================");
    }
}
