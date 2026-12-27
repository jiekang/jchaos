package jchaos.watch;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class CiLogExcerptTest {

    private static final int CAP = CiFailureLog.MAX_JOB_BYTES;
    private static final String TS = "2026-12-26T19:04:08.8359024Z ";

    private static String passed(String test) {
        return TS + "TEST: " + test + "\n" + TS + "  main: 0.04 seconds\n" + TS + "TEST RESULT: Passed. Execution successful\n"
                + TS + "--------------------------------------------------\n";
    }

    private static String failed(String test, String error) {
        return TS + "TEST: " + test + "\n" + TS + "STDERR:\n" + TS + error + "\n" + TS + "\tat Basic.main(Basic.java:121)\n"
                + TS + "TEST RESULT: Failed. Execution failed: " + error + "\n"
                + TS + "--------------------------------------------------\n";
    }

    private static String passedTests(int count) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < count; i++) {
            out.append(passed("java/lang/Passed" + i + ".java"));
        }
        return out.toString();
    }

    private static int bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    @Test
    void aLogWithinTheCapIsKeptWhole() {
        String log = passed("a/A.java") + failed("b/B.java", "java.lang.AssertionError");

        assertThat(CiLogExcerpt.excerpt(log, CAP)).isEqualTo(log);
    }

    @Test
    void aFailedTestFarFromTheEndOfALongLogIsKeptWithItsOutput() {
        String error = "java.lang.IllegalArgumentException: Invalid version string: '11.0.34-internal+0-robo[bot]'";
        String log = "setup line\n" + passedTests(1000) + failed("java/lang/Runtime/Version/Basic.java", error)
                + passedTests(3000) + TS + "Test results: passed: 4000; failed: 1\n";
        assertThat(bytes(log)).isGreaterThan(CAP + 150 * 1024);

        String excerpt = CiLogExcerpt.excerpt(log, CAP);

        assertThat(bytes(excerpt)).isLessThanOrEqualTo(CAP);
        assertThat(excerpt).contains("[jchaos: failed tests: 1]\n  java/lang/Runtime/Version/Basic.java\n");
        assertThat(excerpt).contains(TS + "TEST: java/lang/Runtime/Version/Basic.java\n" + TS + "STDERR:\n" + TS + error + "\n");
        assertThat(excerpt).contains(TS + "TEST RESULT: Failed. Execution failed: " + error + "\n");
        assertThat(excerpt).endsWith(TS + "Test results: passed: 4000; failed: 1\n");
        assertThat(excerpt).doesNotContain("setup line");
    }

    @Test
    void aFailedTestInsideTheEndOfTheLogIsNotRepeated() {
        String log = passedTests(3000) + failed("x/Late.java", "boom") + passedTests(10);
        assertThat(bytes(log)).isGreaterThan(CAP);

        String excerpt = CiLogExcerpt.excerpt(log, CAP);

        assertThat(excerpt).contains("[jchaos: failed tests: 1]\n  x/Late.java\n");
        assertThat(excerpt.split("TEST: x/Late.java", -1)).hasSize(2);
        assertThat(bytes(excerpt)).isLessThanOrEqualTo(CAP);
    }

    @Test
    void severalFailedTestsAreListedAndEachKeepsItsOwnOutput() {
        String log = passedTests(1500) + failed("one/One.java", "error one") + passedTests(1500)
                + failed("two/Two.java", "error two") + passedTests(3000);

        String excerpt = CiLogExcerpt.excerpt(log, CAP);

        assertThat(excerpt).contains("[jchaos: failed tests: 2]\n  one/One.java\n  two/Two.java\n");
        assertThat(excerpt).contains(TS + "error one\n").contains(TS + "error two\n");
        assertThat(bytes(excerpt)).isLessThanOrEqualTo(CAP);
    }

    @Test
    void aHugeFailedTestKeepsItsFirstLineAndItsEnd() {
        StringBuilder block = new StringBuilder(TS + "TEST: huge/Huge.java\n");
        for (int i = 0; i < 2000; i++) {
            block.append(TS).append("noise line ").append(i).append(" ".repeat(40)).append('\n');
        }
        block.append(TS).append("the real error\n").append(TS).append("TEST RESULT: Failed. Execution failed\n");
        String log = passedTests(3000) + block + passedTests(3000);

        String excerpt = CiLogExcerpt.excerpt(log, CAP);

        assertThat(excerpt).contains(TS + "TEST: huge/Huge.java\n[jchaos: ");
        assertThat(excerpt).contains(TS + "the real error\n" + TS + "TEST RESULT: Failed. Execution failed\n");
        assertThat(excerpt).doesNotContain("noise line 0 ");
        assertThat(bytes(excerpt)).isLessThanOrEqualTo(CAP);
    }

    @Test
    void aLongLogWithoutAFailedTestIsCutToItsLastBytes() {
        String log = "a".repeat(100 * 1024) + "b".repeat(CAP);

        assertThat(CiLogExcerpt.excerpt(log, CAP)).isEqualTo("b".repeat(CAP));
    }

    @Test
    void anActionLineThatSaysFailedIsNotAFailedTest() {
        String log = passedTests(3000) + TS + "ACTION: main -- Failed. Execution failed\n" + passedTests(10);

        assertThat(CiLogExcerpt.excerpt(log, CAP)).doesNotContain("[jchaos:");
    }
}
