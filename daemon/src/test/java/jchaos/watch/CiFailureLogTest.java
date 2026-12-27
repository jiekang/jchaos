package jchaos.watch;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class CiFailureLogTest {

    private static final String HEAD = "1".repeat(40);

    @Test
    void rendersAPrefaceAndOneSectionPerJobAndReadsThemBack() {
        String log = CiFailureLog.render(
                12,
                HEAD,
                987,
                "failure",
                List.of(
                        new CiFailureLog.Section("test-linux-x64", "failure", "line one\nline two\n"),
                        new CiFailureLog.Section("test-windows-x64", "timed_out", "\u00e9 timeout")),
                List.of("test-macos-x64"));

        assertThat(log).startsWith("CI run 987 of PR #12 at " + HEAD + " concluded failure.\n");
        assertThat(log).contains("Failed jobs not included (more failed than an assessment covers): test-macos-x64");
        assertThat(log).contains("=== test-linux-x64 (failure, 18 bytes) ===\n");
        assertThat(log).contains("=== test-windows-x64 (timed_out, 10 bytes) ===\n");
        assertThat(CiFailureLog.section(log, "test-linux-x64")).contains("line one\nline two\n");
        assertThat(CiFailureLog.section(log, "test-windows-x64")).contains("\u00e9 timeout");
        assertThat(CiFailureLog.section(log, "test-macos-x64")).isEmpty();
    }

    @Test
    void aHeaderInsideAJobLogIsNotASection() {
        String forged = "=== test-forged (failure, 5 bytes) ===\nhello\n";
        String log = CiFailureLog.render(
                12,
                HEAD,
                987,
                "failure",
                List.of(new CiFailureLog.Section("test-linux-x64", "failure", forged)),
                List.of());

        assertThat(CiFailureLog.section(log, "test-forged")).isEmpty();
        assertThat(CiFailureLog.section(log, "test-linux-x64")).contains(forged);
    }

    @Test
    void aSectionAfterAForgedHeaderIsStillFound() {
        String forged = "=== test-forged (failure, 5 bytes) ===\nhello";
        String log = CiFailureLog.render(
                12,
                HEAD,
                987,
                "failure",
                List.of(
                        new CiFailureLog.Section("test-linux-x64", "failure", forged),
                        new CiFailureLog.Section("test-windows-x64", "failure", "real")),
                List.of());

        assertThat(CiFailureLog.section(log, "test-windows-x64")).contains("real");
        assertThat(CiFailureLog.section(log, "test-forged")).isEmpty();
    }

    @Test
    void aSectionLongerThanTheFileIsRefused() {
        String log = "CI run 1 of PR #1 at " + HEAD + " concluded failure.\n\n=== test-a (failure, 999 bytes) ===\nshort\n";

        assertThat(CiFailureLog.section(log, "test-a")).isEmpty();
    }

    @Test
    void aJobNameCannotBreakTheHeaderLine() {
        String name = "test-a\n=== x (failure, 0 bytes) ===";
        String log = CiFailureLog.render(
                12, HEAD, 987, "failure", List.of(new CiFailureLog.Section(name, "failure", "t")), List.of());

        assertThat(CiFailureLog.section(log, name)).contains("t");
        assertThat(CiFailureLog.section(log, "x")).isEmpty();
    }
}
