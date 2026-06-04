package com.filesearch;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.RepeatedTest;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link ResultCollector}.
 * Covers result storage, unmodifiable views, sorted results, thread registration,
 * task lifecycle coordination, visited-path tracking, timer, and concurrent access.
 */
@DisplayName("ResultCollector")
class ResultCollectorTest {

    private ResultCollector collector;

    @BeforeEach
    void setUp() {
        collector = new ResultCollector();
    }

    // -----------------------------------------------------------------------
    // Result storage
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Result storage and counting")
    class ResultStorage {

        @Test
        @DisplayName("addResult + getResultCount returns the correct count")
        void addResultAndGetResultCountReturnsCorrectCount() {
            collector.addResult("/tmp/a.txt");
            collector.addResult("/tmp/b.txt");
            collector.addResult("/tmp/c.txt");

            assertEquals(3, collector.getResultCount(),
                    "Result count should equal the number of added results");
        }

        @Test
        @DisplayName("getResultCount returns 0 for a fresh collector")
        void getResultCountReturnsZeroWhenEmpty() {
            assertEquals(0, collector.getResultCount());
        }

        @Test
        @DisplayName("getResults contains all added paths")
        void getResultsContainsAllAddedPaths() {
            collector.addResult("/a");
            collector.addResult("/b");

            Collection<String> results = collector.getResults();
            assertTrue(results.contains("/a"));
            assertTrue(results.contains("/b"));
            assertEquals(2, results.size());
        }

        @Test
        @DisplayName("getResults returns an unmodifiable collection (throws on add)")
        void getResultsReturnsUnmodifiableCollection() {
            collector.addResult("/x");

            Collection<String> results = collector.getResults();

            assertThrows(UnsupportedOperationException.class,
                    () -> results.add("/should-fail"),
                    "Adding to the unmodifiable collection should throw UnsupportedOperationException");
        }

        @Test
        @DisplayName("getResults returns an unmodifiable collection (throws on remove)")
        void getResultsReturnsUnmodifiableCollectionOnRemove() {
            collector.addResult("/x");

            Collection<String> results = collector.getResults();

            assertThrows(UnsupportedOperationException.class,
                    () -> results.remove("/x"),
                    "Removing from the unmodifiable collection should throw UnsupportedOperationException");
        }
    }

    // -----------------------------------------------------------------------
    // Sorted results
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Sorted results")
    class SortedResults {

        @Test
        @DisplayName("getSortedResults returns alphabetically sorted list")
        void getSortedResultsReturnsAlphabeticallySortedList() {
            collector.addResult("/c/zebra.txt");
            collector.addResult("/a/apple.txt");
            collector.addResult("/b/mango.txt");

            List<String> sorted = collector.getSortedResults();

            assertEquals(3, sorted.size());
            assertEquals("/a/apple.txt", sorted.get(0));
            assertEquals("/b/mango.txt", sorted.get(1));
            assertEquals("/c/zebra.txt", sorted.get(2));
        }

        @Test
        @DisplayName("getSortedResults returns empty list when no results exist")
        void getSortedResultsReturnsEmptyListWhenNoResults() {
            List<String> sorted = collector.getSortedResults();
            assertTrue(sorted.isEmpty());
        }

        @Test
        @DisplayName("getSortedResults returns an unmodifiable list")
        void getSortedResultsReturnsUnmodifiableList() {
            collector.addResult("/a");

            List<String> sorted = collector.getSortedResults();

            assertThrows(UnsupportedOperationException.class,
                    () -> sorted.add("/should-fail"));
        }
    }

    // -----------------------------------------------------------------------
    // Thread registration
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Thread registration")
    class ThreadRegistration {

        @Test
        @DisplayName("registerThread from the same thread twice yields count = 1")
        void registerThreadFromSameThreadTwiceYieldsCountOne() {
            collector.registerThread();
            collector.registerThread();

            assertEquals(1, collector.getThreadCount(),
                    "Registering the same thread twice should still report 1 unique thread");
        }

        @Test
        @DisplayName("registerThread from two different threads yields count = 2")
        void registerThreadFromDifferentThreadsYieldsCorrectCount() throws InterruptedException {
            collector.registerThread(); // main thread

            Thread other = new Thread(collector::registerThread);
            other.start();
            other.join();

            assertEquals(2, collector.getThreadCount(),
                    "Two distinct threads should yield a count of 2");
        }

        @Test
        @DisplayName("getThreadCount returns 0 when no threads are registered")
        void getThreadCountReturnsZeroInitially() {
            assertEquals(0, collector.getThreadCount());
        }
    }

    // -----------------------------------------------------------------------
    // Task lifecycle coordination
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Task lifecycle (taskSubmitted / taskCompleted / awaitCompletion)")
    class TaskLifecycle {

        @Test
        @DisplayName("awaitCompletion returns true when pending count reaches 0")
        void awaitCompletionReturnsTrueWhenAllTasksComplete() throws InterruptedException {
            collector.taskSubmitted();

            // Complete the task in a separate thread after a short delay
            new Thread(() -> {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                collector.taskCompleted();
            }).start();

            boolean completed = collector.awaitCompletion(2, TimeUnit.SECONDS);

            assertTrue(completed, "awaitCompletion should return true when all tasks complete");
        }

        @Test
        @DisplayName("awaitCompletion returns true immediately when no tasks submitted")
        void awaitCompletionReturnsTrueImmediatelyWhenNoTasks() throws InterruptedException {
            boolean completed = collector.awaitCompletion(1, TimeUnit.SECONDS);
            assertTrue(completed,
                    "awaitCompletion should return true immediately if no tasks were ever submitted");
        }

        @Test
        @DisplayName("awaitCompletion returns false on timeout when tasks are still pending")
        void awaitCompletionReturnsFalseOnTimeout() throws InterruptedException {
            collector.taskSubmitted();
            // Never call taskCompleted → should time out

            boolean completed = collector.awaitCompletion(100, TimeUnit.MILLISECONDS);

            assertFalse(completed,
                    "awaitCompletion should return false when the timeout elapses before completion");

            // Clean up: complete the task so there's no dangling state
            collector.taskCompleted();
        }

        @Test
        @DisplayName("Multiple taskSubmitted calls require matching taskCompleted calls")
        void multipleSubmitRequiresMatchingComplete() throws InterruptedException {
            collector.taskSubmitted();
            collector.taskSubmitted();
            collector.taskSubmitted();

            // Complete two — should still be pending
            collector.taskCompleted();
            collector.taskCompleted();

            boolean stillPending = collector.awaitCompletion(50, TimeUnit.MILLISECONDS);
            assertFalse(stillPending, "One task is still pending, should time out");

            // Complete the last one
            collector.taskCompleted();

            boolean nowComplete = collector.awaitCompletion(1, TimeUnit.SECONDS);
            assertTrue(nowComplete, "All tasks completed, should return true");
        }
    }

    // -----------------------------------------------------------------------
    // tryVisit (visited-path tracking)
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("tryVisit (visited-path deduplication)")
    class TryVisit {

        @Test
        @DisplayName("tryVisit returns true the first time for a path")
        void tryVisitReturnsTrueFirstTime() {
            Path path = Paths.get("/some/directory");
            assertTrue(collector.tryVisit(path),
                    "First visit to a path should return true");
        }

        @Test
        @DisplayName("tryVisit returns false the second time for the same path")
        void tryVisitReturnsFalseSecondTime() {
            Path path = Paths.get("/some/directory");
            collector.tryVisit(path);

            assertFalse(collector.tryVisit(path),
                    "Second visit to the same path should return false");
        }

        @Test
        @DisplayName("tryVisit returns true for different paths")
        void tryVisitReturnsTrueForDifferentPaths() {
            assertTrue(collector.tryVisit(Paths.get("/a")));
            assertTrue(collector.tryVisit(Paths.get("/b")));
            assertTrue(collector.tryVisit(Paths.get("/c")));
        }
    }

    // -----------------------------------------------------------------------
    // Timer
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Timer (startTimer / stopTimer / getElapsedTimeMs)")
    class Timer {

        @Test
        @DisplayName("getElapsedTimeMs returns a non-negative value after start/stop")
        void elapsedTimeIsNonNegative() throws InterruptedException {
            collector.startTimer();
            Thread.sleep(50);
            collector.stopTimer();

            long elapsed = collector.getElapsedTimeMs();
            assertTrue(elapsed >= 0,
                    "Elapsed time should be non-negative, but was: " + elapsed);
        }

        @Test
        @DisplayName("getElapsedTimeMs reflects real wall-clock delay")
        void elapsedTimeReflectsWallClockDelay() throws InterruptedException {
            collector.startTimer();
            Thread.sleep(100);
            collector.stopTimer();

            long elapsed = collector.getElapsedTimeMs();
            // Allow generous tolerance (50ms–500ms) to accommodate CI/slow machines
            assertTrue(elapsed >= 50 && elapsed <= 500,
                    "Expected elapsed ~100ms but got: " + elapsed + "ms");
        }
    }

    // -----------------------------------------------------------------------
    // Metrics
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Metrics (directories scanned, warnings, quiet mode)")
    class Metrics {

        @Test
        @DisplayName("incrementDirectoriesScanned increments the counter")
        void incrementDirectoriesScanned() {
            collector.incrementDirectoriesScanned();
            collector.incrementDirectoriesScanned();
            assertEquals(2, collector.getDirectoriesScanned());
        }

        @Test
        @DisplayName("incrementWarningCount increments the counter")
        void incrementWarningCount() {
            collector.incrementWarningCount();
            assertEquals(1, collector.getWarningCount());
        }

        @Test
        @DisplayName("quiet mode can be toggled")
        void quietModeToggle() {
            assertFalse(collector.isQuiet(), "Default should be non-quiet");
            collector.setQuiet(true);
            assertTrue(collector.isQuiet());
            collector.setQuiet(false);
            assertFalse(collector.isQuiet());
        }
    }

    // -----------------------------------------------------------------------
    // Concurrent addResult (thread safety)
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Concurrent access")
    class ConcurrentAccess {

        @RepeatedTest(5)
        @DisplayName("Concurrent addResult from multiple threads loses no data")
        void concurrentAddResultLosesNoData() throws InterruptedException {
            final int threadCount = 10;
            final int resultsPerThread = 1_000;
            final int expectedTotal = threadCount * resultsPerThread;

            ExecutorService pool = Executors.newFixedThreadPool(threadCount);
            CountDownLatch startLatch = new CountDownLatch(1);
            CountDownLatch doneLatch = new CountDownLatch(threadCount);

            for (int t = 0; t < threadCount; t++) {
                final int threadId = t;
                pool.submit(() -> {
                    try {
                        startLatch.await(); // synchronise start
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    for (int i = 0; i < resultsPerThread; i++) {
                        collector.addResult("/thread-" + threadId + "/file-" + i);
                    }
                    doneLatch.countDown();
                });
            }

            startLatch.countDown(); // fire!
            assertTrue(doneLatch.await(10, TimeUnit.SECONDS), "All threads should finish in time");

            assertEquals(expectedTotal, collector.getResultCount(),
                    "No results should be lost under concurrent writes");
            assertEquals(expectedTotal, collector.getResults().size(),
                    "Collection size should match the atomic counter");

            pool.shutdownNow();
        }

        @Test
        @DisplayName("Concurrent registerThread from many threads counts all unique threads")
        void concurrentRegisterThread() throws InterruptedException {
            final int threadCount = 8;
            ExecutorService pool = Executors.newFixedThreadPool(threadCount);
            CountDownLatch done = new CountDownLatch(threadCount);

            for (int i = 0; i < threadCount; i++) {
                pool.submit(() -> {
                    collector.registerThread();
                    done.countDown();
                });
            }

            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertEquals(threadCount, collector.getThreadCount(),
                    "Each pool thread is unique, so count should equal threadCount");

            pool.shutdownNow();
        }

        @Test
        @DisplayName("awaitCompletion wakes up promptly when last task completes")
        void awaitCompletionWakesUpPromptly() throws InterruptedException {
            collector.taskSubmitted();

            AtomicBoolean result = new AtomicBoolean(false);
            Thread waiter = new Thread(() -> {
                try {
                    result.set(collector.awaitCompletion(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            waiter.start();

            // Give waiter time to enter wait()
            Thread.sleep(50);
            collector.taskCompleted();

            waiter.join(2_000);
            assertFalse(waiter.isAlive(), "Waiter thread should have finished");
            assertTrue(result.get(), "awaitCompletion should return true");
        }
    }
}
