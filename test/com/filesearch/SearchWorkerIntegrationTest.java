package com.filesearch;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for the full search pipeline ({@link SearchWorker} +
 * {@link ResultCollector} + {@link ExecutorService}).
 * <p>
 * Each test creates a temporary directory tree with known files, runs a real
 * concurrent search via {@link SearchWorker}, and verifies the results.
 */
@DisplayName("SearchWorker integration tests")
class SearchWorkerIntegrationTest {

    private ExecutorService executor;
    private ResultCollector collector;

    @BeforeEach
    void setUp() {
        executor = Executors.newFixedThreadPool(4);
        collector = new ResultCollector();
        collector.setQuiet(true); // suppress stderr output during tests
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        executor.shutdownNow();
        executor.awaitTermination(2, TimeUnit.SECONDS);
    }

    /**
     * Helper: submits a SearchWorker for the given root and waits for completion.
     */
    private void runSearch(Path root, Predicate<String> matcher) throws InterruptedException {
        collector.startTimer();
        collector.taskSubmitted();
        executor.submit(new SearchWorker(root, matcher, collector, executor));

        boolean completed = collector.awaitCompletion(10, TimeUnit.SECONDS);
        collector.stopTimer();

        assertTrue(completed, "Search should complete within the timeout");
    }

    // -----------------------------------------------------------------------
    // Basic flat-directory search
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Flat directory search")
    class FlatDirectory {

        @Test
        @DisplayName("Finds matching files in a single directory")
        void findsMatchingFilesInFlatDir(@TempDir Path tempDir) throws Exception {
            // Create files
            Files.createFile(tempDir.resolve("Main.java"));
            Files.createFile(tempDir.resolve("Helper.java"));
            Files.createFile(tempDir.resolve("readme.txt"));
            Files.createFile(tempDir.resolve("notes.md"));

            Predicate<String> matcher = FileSearcher.createMatcher("*.java", false);
            runSearch(tempDir, matcher);

            assertEquals(2, collector.getResultCount(),
                    "Should find exactly 2 .java files");

            Collection<String> results = collector.getResults();
            assertTrue(results.stream().anyMatch(r -> r.endsWith("Main.java")),
                    "Should find Main.java");
            assertTrue(results.stream().anyMatch(r -> r.endsWith("Helper.java")),
                    "Should find Helper.java");
        }

        @Test
        @DisplayName("Returns zero results when no files match")
        void returnsZeroResultsWhenNoMatch(@TempDir Path tempDir) throws Exception {
            Files.createFile(tempDir.resolve("data.csv"));
            Files.createFile(tempDir.resolve("image.png"));

            Predicate<String> matcher = FileSearcher.createMatcher("*.java", false);
            runSearch(tempDir, matcher);

            assertEquals(0, collector.getResultCount(),
                    "No .java files exist, count should be 0");
            assertTrue(collector.getResults().isEmpty());
        }

        @Test
        @DisplayName("Returns zero results for an empty directory")
        void returnsZeroResultsForEmptyDir(@TempDir Path tempDir) throws Exception {
            Predicate<String> matcher = FileSearcher.createMatcher("*.java", false);
            runSearch(tempDir, matcher);

            assertEquals(0, collector.getResultCount());
        }
    }

    // -----------------------------------------------------------------------
    // Recursive search (sub-directories)
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Recursive search with subdirectories")
    class RecursiveSearch {

        @Test
        @DisplayName("Discovers files in nested subdirectories")
        void discoversFilesInNestedSubdirectories(@TempDir Path tempDir) throws Exception {
            /*
             * Directory tree:
             *   tempDir/
             *     top.java
             *     sub1/
             *       a.java
             *       sub1a/
             *         deep.java
             *     sub2/
             *       b.txt
             *       c.java
             */
            Files.createFile(tempDir.resolve("top.java"));

            Path sub1 = Files.createDirectory(tempDir.resolve("sub1"));
            Files.createFile(sub1.resolve("a.java"));

            Path sub1a = Files.createDirectory(sub1.resolve("sub1a"));
            Files.createFile(sub1a.resolve("deep.java"));

            Path sub2 = Files.createDirectory(tempDir.resolve("sub2"));
            Files.createFile(sub2.resolve("b.txt"));
            Files.createFile(sub2.resolve("c.java"));

            Predicate<String> matcher = FileSearcher.createMatcher("*.java", false);
            runSearch(tempDir, matcher);

            assertEquals(4, collector.getResultCount(),
                    "Should find top.java, a.java, deep.java, c.java");

            List<String> sorted = collector.getSortedResults();
            assertTrue(sorted.stream().anyMatch(p -> p.endsWith("top.java")));
            assertTrue(sorted.stream().anyMatch(p -> p.endsWith("a.java")));
            assertTrue(sorted.stream().anyMatch(p -> p.endsWith("deep.java")));
            assertTrue(sorted.stream().anyMatch(p -> p.endsWith("c.java")));
        }

        @Test
        @DisplayName("Directories scanned count is accurate")
        void directoriesScannedCountIsAccurate(@TempDir Path tempDir) throws Exception {
            /*
             *   tempDir/
             *     d1/
             *       d1a/
             *     d2/
             */
            Path d1 = Files.createDirectory(tempDir.resolve("d1"));
            Files.createDirectory(d1.resolve("d1a"));
            Files.createDirectory(tempDir.resolve("d2"));

            Predicate<String> matcher = FileSearcher.createMatcher("*.nope", false);
            runSearch(tempDir, matcher);

            // 4 directories: tempDir, d1, d1a, d2
            assertEquals(4, collector.getDirectoriesScanned(),
                    "Should scan tempDir + d1 + d1a + d2 = 4 directories");
        }

        @Test
        @DisplayName("Thread count is at least 1 after search")
        void threadCountIsAtLeastOne(@TempDir Path tempDir) throws Exception {
            Files.createFile(tempDir.resolve("a.txt"));

            Predicate<String> matcher = FileSearcher.createMatcher("*.txt", false);
            runSearch(tempDir, matcher);

            assertTrue(collector.getThreadCount() >= 1,
                    "At least one worker thread should have registered");
        }
    }

    // -----------------------------------------------------------------------
    // Substring matching integration
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Substring matching in full pipeline")
    class SubstringIntegration {

        @Test
        @DisplayName("Substring matcher finds files containing the term")
        void substringMatcherFindsFiles(@TempDir Path tempDir) throws Exception {
            Files.createFile(tempDir.resolve("Q3_report_final.pdf"));
            Files.createFile(tempDir.resolve("ANNUAL_REPORT.docx"));
            Files.createFile(tempDir.resolve("budget.xlsx"));
            Files.createFile(tempDir.resolve("reported_issues.log"));

            Predicate<String> matcher = FileSearcher.createMatcher("report", false);
            runSearch(tempDir, matcher);

            assertEquals(3, collector.getResultCount(),
                    "Should find 3 files containing 'report' (case-insensitive)");
        }
    }

    // -----------------------------------------------------------------------
    // Symlink loop detection
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Symlink loop detection")
    class SymlinkLoop {

        @Test
        @DisplayName("Circular symlink does not cause infinite loop or hang")
        @DisabledOnOs(OS.WINDOWS) // Windows needs special permissions for symlinks
        void circularSymlinkDoesNotHang(@TempDir Path tempDir) throws Exception {
            /*
             *   tempDir/
             *     real_dir/
             *       file.java
             *       loop -> tempDir/real_dir   (circular!)
             */
            Path realDir = Files.createDirectory(tempDir.resolve("real_dir"));
            Files.createFile(realDir.resolve("file.java"));

            // Create circular symlink: real_dir/loop → real_dir
            Path symlinkPath = realDir.resolve("loop");
            try {
                Files.createSymbolicLink(symlinkPath, realDir);
            } catch (UnsupportedOperationException | IOException e) {
                // Symlinks not supported — skip this test gracefully
                return;
            }

            Predicate<String> matcher = FileSearcher.createMatcher("*.java", false);
            runSearch(tempDir, matcher);

            // If we reach here, the search didn't hang — that's the main assertion.
            // It should find file.java exactly once.
            assertEquals(1, collector.getResultCount(),
                    "Should find file.java once despite the circular symlink");
        }

        @Test
        @DisplayName("Symlink to a sibling directory works without duplication")
        @DisabledOnOs(OS.WINDOWS)
        void symlinkToSiblingDirectoryNoDuplication(@TempDir Path tempDir) throws Exception {
            /*
             *   tempDir/
             *     dirA/
             *       a.txt
             *     dirB/
             *       link_to_a -> dirA   (cross-link, not circular, but should not double-count)
             */
            Path dirA = Files.createDirectory(tempDir.resolve("dirA"));
            Files.createFile(dirA.resolve("a.txt"));

            Path dirB = Files.createDirectory(tempDir.resolve("dirB"));

            try {
                Files.createSymbolicLink(dirB.resolve("link_to_a"), dirA);
            } catch (UnsupportedOperationException | IOException e) {
                return; // skip if symlinks not supported
            }

            Predicate<String> matcher = FileSearcher.createMatcher("*.txt", false);
            runSearch(tempDir, matcher);

            // a.txt should be found once via dirA; the symlink re-visit should be skipped
            assertEquals(1, collector.getResultCount(),
                    "a.txt should only appear once even though a symlink also points to dirA");
        }
    }

    // -----------------------------------------------------------------------
    // Mixed file types and matcher modes
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Mixed scenarios")
    class MixedScenarios {

        @Test
        @DisplayName("Regex matcher works in full pipeline")
        void regexMatcherInPipeline(@TempDir Path tempDir) throws Exception {
            Files.createFile(tempDir.resolve("app.log"));
            Files.createFile(tempDir.resolve("error.log"));
            Files.createFile(tempDir.resolve("app.log.bak"));
            Files.createFile(tempDir.resolve("debug.txt"));

            Predicate<String> matcher = FileSearcher.createMatcher(".*\\.log$", true);
            runSearch(tempDir, matcher);

            assertEquals(2, collector.getResultCount(),
                    "Should find app.log and error.log but not app.log.bak or debug.txt");
        }

        @Test
        @DisplayName("Glob wildcard matcher works in full pipeline")
        void globWildcardInPipeline(@TempDir Path tempDir) throws Exception {
            Path sub = Files.createDirectory(tempDir.resolve("tests"));
            Files.createFile(sub.resolve("test_main.java"));
            Files.createFile(sub.resolve("test_utils.java"));
            Files.createFile(sub.resolve("main_test.java"));

            Predicate<String> matcher = FileSearcher.createMatcher("test_*", false);
            runSearch(tempDir, matcher);

            assertEquals(2, collector.getResultCount(),
                    "Should find test_main.java and test_utils.java but not main_test.java");
        }

        @Test
        @DisplayName("getSortedResults returns paths in alphabetical order after real search")
        void sortedResultsAfterRealSearch(@TempDir Path tempDir) throws Exception {
            Files.createFile(tempDir.resolve("c_file.txt"));
            Files.createFile(tempDir.resolve("a_file.txt"));
            Files.createFile(tempDir.resolve("b_file.txt"));

            Predicate<String> matcher = FileSearcher.createMatcher("*.txt", false);
            runSearch(tempDir, matcher);

            List<String> sorted = collector.getSortedResults();
            assertEquals(3, sorted.size());
            // Since they share a common prefix (the temp dir path), alphabetical ordering
            // by full path is effectively alphabetical by file name.
            assertTrue(sorted.get(0).endsWith("a_file.txt"));
            assertTrue(sorted.get(1).endsWith("b_file.txt"));
            assertTrue(sorted.get(2).endsWith("c_file.txt"));
        }

        @Test
        @DisplayName("Elapsed time is non-negative after a real search")
        void elapsedTimeIsNonNegative(@TempDir Path tempDir) throws Exception {
            Files.createFile(tempDir.resolve("test.txt"));

            Predicate<String> matcher = FileSearcher.createMatcher("*.txt", false);
            runSearch(tempDir, matcher);

            assertTrue(collector.getElapsedTimeMs() >= 0,
                    "Elapsed time should be non-negative");
        }
    }

    // -----------------------------------------------------------------------
    // Constructor null-checks
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("SearchWorker constructor validation")
    class ConstructorValidation {

        @Test
        @DisplayName("Null directory throws NullPointerException")
        void nullDirectoryThrows() {
            assertThrows(NullPointerException.class,
                    () -> new SearchWorker(null, s -> true, collector, executor));
        }

        @Test
        @DisplayName("Null matcher throws NullPointerException")
        void nullMatcherThrows(@TempDir Path tempDir) {
            assertThrows(NullPointerException.class,
                    () -> new SearchWorker(tempDir, null, collector, executor));
        }

        @Test
        @DisplayName("Null collector throws NullPointerException")
        void nullCollectorThrows(@TempDir Path tempDir) {
            assertThrows(NullPointerException.class,
                    () -> new SearchWorker(tempDir, s -> true, null, executor));
        }

        @Test
        @DisplayName("Null executor throws NullPointerException")
        void nullExecutorThrows(@TempDir Path tempDir) {
            assertThrows(NullPointerException.class,
                    () -> new SearchWorker(tempDir, s -> true, collector, null));
        }
    }
}
