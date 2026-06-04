package com.filesearch;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.function.Predicate;
import java.util.regex.PatternSyntaxException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for the matcher factory method {@link FileSearcher#createMatcher(String, boolean)}.
 * <p>
 * The method is package-private, so this test class resides in the same package.
 * Tests cover all five matching strategies: glob extension ({@code *.ext}),
 * plain extension ({@code .ext}), substring, simple glob with wildcards
 * ({@code *} / {@code ?}), and full regex mode.
 */
@DisplayName("FileSearcher.createMatcher (search term matching)")
class SearchWorkerMatcherTest {

    // -----------------------------------------------------------------------
    // Glob extension: *.ext
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Glob extension pattern (*.ext)")
    class GlobExtension {

        @Test
        @DisplayName("*.java matches Main.java")
        void starJavaMatchesMainJava() {
            Predicate<String> matcher = FileSearcher.createMatcher("*.java", false);
            assertTrue(matcher.test("Main.java"));
        }

        @Test
        @DisplayName("*.java does not match Main.txt")
        void starJavaDoesNotMatchMainTxt() {
            Predicate<String> matcher = FileSearcher.createMatcher("*.java", false);
            assertFalse(matcher.test("Main.txt"));
        }

        @ParameterizedTest(name = "*.java matches \"{0}\"")
        @ValueSource(strings = {"App.java", "UTILS.JAVA", "test.Java", "MyClass.java"})
        @DisplayName("*.java matches various .java files (case-insensitive)")
        void starJavaMatchesVariousJavaFiles(String fileName) {
            Predicate<String> matcher = FileSearcher.createMatcher("*.java", false);
            assertTrue(matcher.test(fileName),
                    "Expected *.java to match " + fileName);
        }

        @ParameterizedTest(name = "*.java does not match \"{0}\"")
        @ValueSource(strings = {"Main.txt", "readme.md", "App.class", "java.py"})
        @DisplayName("*.java does not match non-.java files")
        void starJavaDoesNotMatchNonJavaFiles(String fileName) {
            Predicate<String> matcher = FileSearcher.createMatcher("*.java", false);
            assertFalse(matcher.test(fileName),
                    "Expected *.java NOT to match " + fileName);
        }
    }

    // -----------------------------------------------------------------------
    // Plain extension: .ext
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Plain extension pattern (.ext)")
    class PlainExtension {

        @Test
        @DisplayName(".txt matches notes.txt")
        void dotTxtMatchesNotesTxt() {
            Predicate<String> matcher = FileSearcher.createMatcher(".txt", false);
            assertTrue(matcher.test("notes.txt"));
        }

        @Test
        @DisplayName(".txt does not match notes.java")
        void dotTxtDoesNotMatchNotesJava() {
            Predicate<String> matcher = FileSearcher.createMatcher(".txt", false);
            assertFalse(matcher.test("notes.java"));
        }

        @Test
        @DisplayName(".txt matches NOTES.TXT (case-insensitive)")
        void dotTxtIsCaseInsensitive() {
            Predicate<String> matcher = FileSearcher.createMatcher(".txt", false);
            assertTrue(matcher.test("NOTES.TXT"));
        }

        @Test
        @DisplayName(".log matches app.log")
        void dotLogMatchesAppLog() {
            Predicate<String> matcher = FileSearcher.createMatcher(".log", false);
            assertTrue(matcher.test("app.log"));
        }
    }

    // -----------------------------------------------------------------------
    // Substring / exact-name match
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Substring match (no wildcards, no leading dot)")
    class SubstringMatch {

        @Test
        @DisplayName("\"report\" matches Q3_report_final.pdf (substring, case-insensitive)")
        void reportMatchesSubstring() {
            Predicate<String> matcher = FileSearcher.createMatcher("report", false);
            assertTrue(matcher.test("Q3_report_final.pdf"),
                    "\"report\" should match as a substring of Q3_report_final.pdf");
        }

        @Test
        @DisplayName("\"report\" matches REPORT.pdf (case-insensitive)")
        void reportMatchesCaseInsensitive() {
            Predicate<String> matcher = FileSearcher.createMatcher("report", false);
            assertTrue(matcher.test("REPORT.pdf"),
                    "\"report\" should match REPORT.pdf case-insensitively");
        }

        @Test
        @DisplayName("\"report\" matches report.txt (exact prefix)")
        void reportMatchesExactPrefix() {
            Predicate<String> matcher = FileSearcher.createMatcher("report", false);
            assertTrue(matcher.test("report.txt"));
        }

        @Test
        @DisplayName("\"report\" does not match unrelated file")
        void reportDoesNotMatchUnrelated() {
            Predicate<String> matcher = FileSearcher.createMatcher("report", false);
            assertFalse(matcher.test("summary.pdf"));
        }

        @ParameterizedTest(name = "\"readme\" matches \"{0}\"")
        @CsvSource({
                "README.md, true",
                "readme, true",
                "my_readme_file.txt, true",
                "unrelated.txt, false"
        })
        @DisplayName("Substring matching with various inputs")
        void substringMatchParameterized(String fileName, boolean expected) {
            Predicate<String> matcher = FileSearcher.createMatcher("readme", false);
            assertEquals(expected, matcher.test(fileName));
        }
    }

    // -----------------------------------------------------------------------
    // Simple glob with wildcards (* and ?)
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Simple glob patterns (with * and ? wildcards)")
    class SimpleGlob {

        @Test
        @DisplayName("test_* matches test_main.java")
        void testStarMatchesTestMain() {
            Predicate<String> matcher = FileSearcher.createMatcher("test_*", false);
            assertTrue(matcher.test("test_main.java"),
                    "test_* should match test_main.java");
        }

        @Test
        @DisplayName("test_* does not match main_test.java")
        void testStarDoesNotMatchMainTest() {
            Predicate<String> matcher = FileSearcher.createMatcher("test_*", false);
            assertFalse(matcher.test("main_test.java"),
                    "test_* should not match main_test.java (doesn't start with test_)");
        }

        @Test
        @DisplayName("test_* matches TEST_UTILS.java (case-insensitive)")
        void testStarIsCaseInsensitive() {
            Predicate<String> matcher = FileSearcher.createMatcher("test_*", false);
            assertTrue(matcher.test("TEST_UTILS.java"));
        }

        @Test
        @DisplayName("data?.csv matches data1.csv (? = single char)")
        void dataQuestionCsvMatchesSingleChar() {
            Predicate<String> matcher = FileSearcher.createMatcher("data?.csv", false);
            assertTrue(matcher.test("data1.csv"),
                    "data?.csv should match data1.csv (? = exactly one character)");
        }

        @Test
        @DisplayName("data?.csv does not match data12.csv (? ≠ two chars)")
        void dataQuestionCsvDoesNotMatchTwoChars() {
            Predicate<String> matcher = FileSearcher.createMatcher("data?.csv", false);
            assertFalse(matcher.test("data12.csv"),
                    "data?.csv should NOT match data12.csv (? matches exactly one char)");
        }

        @Test
        @DisplayName("data?.csv does not match data.csv (? requires exactly one char)")
        void dataQuestionCsvDoesNotMatchZeroChars() {
            Predicate<String> matcher = FileSearcher.createMatcher("data?.csv", false);
            assertFalse(matcher.test("data.csv"),
                    "data?.csv should NOT match data.csv (? requires exactly one character)");
        }

        @Test
        @DisplayName("*_backup.* matches db_backup.sql")
        void complexGlobWithMultipleWildcards() {
            Predicate<String> matcher = FileSearcher.createMatcher("*_backup.*", false);
            assertTrue(matcher.test("db_backup.sql"));
        }
    }

    // -----------------------------------------------------------------------
    // Regex mode
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Regex mode (--regex)")
    class RegexMode {

        @Test
        @DisplayName("regex .*\\.log$ matches app.log")
        void regexLogMatchesAppLog() {
            Predicate<String> matcher = FileSearcher.createMatcher(".*\\.log$", true);
            assertTrue(matcher.test("app.log"),
                    "Regex .*\\.log$ should match app.log");
        }

        @Test
        @DisplayName("regex .*\\.log$ does not match app.log.bak")
        void regexLogDoesNotMatchAppLogBak() {
            Predicate<String> matcher = FileSearcher.createMatcher(".*\\.log$", true);
            assertFalse(matcher.test("app.log.bak"),
                    "Regex .*\\.log$ should NOT match app.log.bak (not ending in .log)");
        }

        @Test
        @DisplayName("regex is case-insensitive")
        void regexIsCaseInsensitive() {
            Predicate<String> matcher = FileSearcher.createMatcher("report", true);
            assertTrue(matcher.test("REPORT.pdf"),
                    "Regex with CASE_INSENSITIVE flag should match REPORT.pdf");
        }

        @Test
        @DisplayName("regex uses find() semantics (partial match)")
        void regexUsesFind() {
            Predicate<String> matcher = FileSearcher.createMatcher("data", true);
            assertTrue(matcher.test("my_database_dump.sql"),
                    "Regex without anchors should match via find() anywhere in the name");
        }

        @ParameterizedTest(name = "regex report_\\d'{'4'}'\\.pdf matches \"{0}\" → {1}")
        @CsvSource({
                "report_2024.pdf, true",
                "report_99.pdf, false",
                "report_12345.pdf, false",
                "REPORT_2024.PDF, true"
        })
        @DisplayName("regex with digit quantifier")
        void regexWithDigitQuantifier(String fileName, boolean expected) {
            Predicate<String> matcher = FileSearcher.createMatcher("report_\\d{4}\\.pdf$", true);
            assertEquals(expected, matcher.test(fileName));
        }

        @Test
        @DisplayName("Invalid regex throws PatternSyntaxException")
        void invalidRegexThrows() {
            assertThrows(PatternSyntaxException.class,
                    () -> FileSearcher.createMatcher("[invalid", true),
                    "An invalid regex pattern should throw PatternSyntaxException");
        }
    }

    // -----------------------------------------------------------------------
    // Edge cases
    // -----------------------------------------------------------------------

    @Nested
    @DisplayName("Edge cases")
    class EdgeCases {

        @Test
        @DisplayName("Empty search term matches everything via substring")
        void emptySearchTermMatchesEverything() {
            Predicate<String> matcher = FileSearcher.createMatcher("", false);
            assertTrue(matcher.test("anything.txt"),
                    "Empty string is a substring of every string");
        }

        @Test
        @DisplayName("Search term with special regex chars is treated literally in non-regex mode")
        void specialCharsAreLiteralInNonRegexMode() {
            // "file(1)" as a substring match — parentheses are NOT regex
            Predicate<String> matcher = FileSearcher.createMatcher("file(1)", false);
            assertTrue(matcher.test("file(1).txt"));
            assertFalse(matcher.test("file1.txt"));
        }
    }
}
