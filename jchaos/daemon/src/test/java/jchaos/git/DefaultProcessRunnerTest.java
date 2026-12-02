package jchaos.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Set;
import jchaos.fakes.FakeExecutables;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link DefaultProcessRunner} against fake executables (implementation guide 13.4). No real git or Podman. */
class DefaultProcessRunnerTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @TempDir
    Path dir;

    private FakeExecutables fakes;
    private final ProcessRunner runner = new DefaultProcessRunner(Clock.systemUTC());

    @BeforeEach
    void harness() {
        fakes = FakeExecutables.in(dir);
    }

    private ProcessSpec spec(String... command) {
        return fakes.pin(ProcessSpec.of(TIMEOUT, command));
    }

    @Test
    void capturesStdoutStderrAndTheExitStatus() {
        fakes.respond("git", 0, "abc123\n", "warning\n");

        ProcessResult result = runner.run(spec("git", "rev-parse", "HEAD"));

        assertThat(result.success()).isTrue();
        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).isEqualTo("abc123\n");
        assertThat(result.stderr()).isEqualTo("warning\n");
        assertThat(result.timedOut()).isFalse();
        assertThat(result.outputTruncated()).isFalse();
        assertThat(result.duration().isNegative()).isFalse();
    }

    @Test
    void aNonZeroExitIsAResultNotAnException() {
        fakes.respond("git", 128, "", "fatal: not a repository\n");

        ProcessResult result = runner.run(spec("git", "status"));

        assertThat(result.success()).isFalse();
        assertThat(result.exitCode()).isEqualTo(128);
        assertThat(result.stderr()).contains("fatal");
    }

    @Test
    void runCheckedThrowsOnANonZeroExit() {
        fakes.respond("git", 1, "", "boom\n");

        assertThatThrownBy(() -> runner.runChecked(spec("git", "fetch")))
                .isInstanceOfSatisfying(ProcessException.class, e -> {
                    assertThat(e.getMessage()).isEqualTo("exit 1: git fetch");
                    assertThat(e.result().stderr()).isEqualTo("boom\n");
                });
    }

    @Test
    void passesArgumentsLiterallyThroughNoShell() {
        fakes.script("git", "printf '%s' \"$1\"");
        String tricky = "$(touch " + dir.resolve("pwned") + "); echo `id` | cat *";

        ProcessResult result = runner.run(spec("git", tricky));

        assertThat(result.stdout()).isEqualTo(tricky);
        assertThat(dir.resolve("pwned")).doesNotExist();
        assertThat(fakes.calls("git")).extracting(FakeExecutables.Call::args).containsExactly(java.util.List.of(tricky));
    }

    @Test
    void runsInTheWorkingDirectory() throws IOException {
        fakes.script("git", "pwd");
        Path work = Files.createDirectory(dir.resolve("work"));

        ProcessResult result = runner.run(spec("git").in(work));

        assertThat(result.stdout().trim()).isEqualTo(work.toRealPath().toString());
        assertThat(fakes.calls("git").get(0).workingDir().toRealPath()).isEqualTo(work.toRealPath());
    }

    @Test
    void writesStdinAndClosesIt() {
        fakes.script("podman", "cat");

        ProcessResult result = runner.run(spec("podman", "load").withStdin("hello\nworld\n"));

        assertThat(result.stdout()).isEqualTo("hello\nworld\n");
    }

    @Test
    void theChildGetsAMinimalEnvironmentPlusTheSpecVariables() {
        fakes.script("git", "env");

        ProcessResult result = runner.run(spec("git").withEnv("GIT_AUTHOR_NAME", "jchaos"));

        Set<String> names = new java.util.TreeSet<>();
        result.stdout().lines().map(line -> line.substring(0, line.indexOf('='))).forEach(names::add);
        Set<String> allowed = new java.util.TreeSet<>(DefaultProcessRunner.INHERITED_ENV);
        allowed.addAll(Set.of("LC_ALL", "GIT_TERMINAL_PROMPT", "GIT_AUTHOR_NAME", "PWD", "SHLVL", "_", "OLDPWD"));
        assertThat(names).isSubsetOf(allowed);
        assertThat(result.stdout()).contains("GIT_AUTHOR_NAME=jchaos").contains("GIT_TERMINAL_PROMPT=0");
        assertThat(result.stdout()).contains("PATH=" + fakes.bin() + ":");
    }

    @Test
    void secretsReachTheChildOnlyThroughTheEnvironmentAndAreMaskedEverywhere() {
        fakes.script("git", "echo \"token=$GITHUB_API_KEY\"; echo \"err $GITHUB_API_KEY\" >&2; exit 3");
        String secret = "ghp_SECRET_VALUE_123";
        ProcessSpec spec = spec("git", "push").withSecretEnv("GITHUB_API_KEY", secret);

        ProcessResult result = runner.run(spec);

        assertThat(result.stdout()).isEqualTo("token=***\n");
        assertThat(result.stderr()).isEqualTo("err ***\n");
        assertThat(fakes.calls("git").get(0).args()).doesNotContain(secret).containsExactly("push");
        assertThat(spec.describe()).doesNotContain(secret);
        assertThatThrownBy(() -> runner.runChecked(spec))
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(secret));
    }

    @Test
    void aSecretCutByTheCaptureLimitLeavesNoPrefix() {
        String secret = "ghp_SECRET_VALUE_123";
        // 40 copies of the secret (800 bytes, 120 once masked), filler, then the secret again. The capture reads the
        // limit (1000) plus the length of the secret (20), so for 201..219 filler bytes the capture ends inside the
        // last copy, and what is left after masking is far below the limit: only the partial-secret trim removes it.
        for (int filler = 201; filler <= 219; filler++) {
            fakes.script(
                    "git",
                    "for i in $(seq 40); do printf '%s' \"$GITHUB_API_KEY\"; done; head -c " + filler
                            + " /dev/zero | tr '\\0' a; printf '%s' \"$GITHUB_API_KEY\"; echo tail");
            ProcessSpec spec = new ProcessSpec(
                            java.util.List.of("git"),
                            java.util.Optional.empty(),
                            java.util.Map.of("PATH", fakes.bin().toString()),
                            Set.of(),
                            java.util.Optional.empty(),
                            TIMEOUT,
                            1000)
                    .withSecretEnv("GITHUB_API_KEY", secret);

            ProcessResult result = runner.run(spec);

            assertThat(result.stdout()).as("filler %d", filler).doesNotContain("ghp").doesNotContain("SECRET");
            assertThat(result.stdout()).as("filler %d", filler).endsWith("a".repeat(filler));
            assertThat(result.stdout()).as("filler %d", filler).hasSizeLessThan(1000);
            assertThat(result.outputTruncated()).as("filler %d", filler).isTrue();
        }
    }

    @Test
    void outputThatFitsOnceMaskedIsNotTruncated() {
        String secret = "ghp_SECRET_VALUE_123";
        fakes.script("git", "printf '%s%s' \"$GITHUB_API_KEY\" \"$GITHUB_API_KEY\"");
        ProcessSpec spec = new ProcessSpec(
                        java.util.List.of("git"),
                        java.util.Optional.empty(),
                        java.util.Map.of("PATH", fakes.bin().toString()),
                        Set.of(),
                        java.util.Optional.empty(),
                        TIMEOUT,
                        25)
                .withSecretEnv("GITHUB_API_KEY", secret);

        ProcessResult result = runner.run(spec);

        // 40 bytes of secret exceed the limit of 25, but 6 bytes of mask do not: nothing is lost, so nothing is truncated.
        assertThat(result.stdout()).isEqualTo("******");
        assertThat(result.outputTruncated()).isFalse();
    }

    @Test
    void aTimeoutKillsTheChildAndItsDescendants() throws IOException {
        Path marker = dir.resolve("late");
        fakes.script("git", "(sleep 3; touch '" + marker + "') & sleep 30");

        ProcessResult result = runner.run(fakes.pin(ProcessSpec.of(Duration.ofMillis(500), "git")));

        assertThat(result.timedOut()).isTrue();
        assertThat(result.success()).isFalse();
        assertThat(result.exitCode()).isEqualTo(-1);
        assertThat(result.duration()).isLessThan(Duration.ofSeconds(10));
        sleep(Duration.ofMillis(3500));
        assertThat(marker).as("the background child was killed with the tree").doesNotExist();
    }

    @Test
    void runCheckedThrowsOnATimeout() {
        fakes.script("git", "sleep 30");

        assertThatThrownBy(() -> runner.runChecked(fakes.pin(ProcessSpec.of(Duration.ofMillis(300), "git", "gc"))))
                .isInstanceOfSatisfying(ProcessException.class, e -> {
                    assertThat(e.getMessage()).startsWith("timed out after PT0.3S");
                    assertThat(e.result().timedOut()).isTrue();
                });
    }

    @Test
    void outputIsBoundedAndTheChildIsNeverBlockedByIt() {
        fakes.script("git", "head -c 2000000 /dev/zero | tr '\\0' a; head -c 5000 /dev/zero | tr '\\0' b >&2");
        ProcessSpec spec = new ProcessSpec(
                java.util.List.of("git"),
                java.util.Optional.empty(),
                java.util.Map.of("PATH", fakes.bin().toString()),
                Set.of(),
                java.util.Optional.empty(),
                TIMEOUT,
                1000);

        ProcessResult result = runner.run(spec);

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).hasSize(1000);
        assertThat(result.stderr()).hasSize(1000);
        assertThat(result.outputTruncated()).isTrue();
    }

    @Test
    void anUnknownExecutableCannotStart() {
        assertThatThrownBy(() -> runner.run(spec("no-such-tool", "x")))
                .isInstanceOf(ProcessException.class)
                .hasMessage("cannot start: no-such-tool x")
                .satisfies(e -> assertThat(((ProcessException) e).result()).isNull());
    }

    @Test
    void theRealPathIsNotConsultedWhenTheSpecPinsOne() {
        // /usr/bin/git may exist on this machine; with the pinned PATH an empty harness must not find it.
        assertThatThrownBy(() -> runner.run(spec("git", "--version"))).isInstanceOf(ProcessException.class);
    }

    @Test
    void relativeAndEmptyPathEntriesAreIgnored() {
        fakes.respond("git", 0, "ok", "");
        Path relative = Path.of("").toAbsolutePath().relativize(fakes.bin());
        ProcessSpec onlyRelative = ProcessSpec.of(TIMEOUT, "git", "--version").withEnv("PATH", relative.toString());
        ProcessSpec emptyEntry = ProcessSpec.of(TIMEOUT, "git", "--version").withEnv("PATH", ":");

        assertThatThrownBy(() -> runner.run(onlyRelative)).isInstanceOf(ProcessException.class);
        assertThatThrownBy(() -> runner.run(emptyEntry)).isInstanceOf(ProcessException.class);
        // An absolute entry after a relative one is still used.
        assertThat(runner.run(ProcessSpec.of(TIMEOUT, "git", "--version")
                        .withEnv("PATH", relative + ":" + fakes.bin()))
                .stdout())
                .isEqualTo("ok");
    }

    @Test
    void recordsEveryCallInOrder() {
        fakes.respond("podman", 0, "", "");

        runner.run(spec("podman", "ps"));
        runner.run(spec("podman", "rm", "-f", "c1"));

        assertThat(fakes.calls("podman"))
                .extracting(FakeExecutables.Call::args)
                .containsExactly(java.util.List.of("ps"), java.util.List.of("rm", "-f", "c1"));
        assertThat(fakes.calls("git")).isEmpty();
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
