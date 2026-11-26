package jchaos.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import jchaos.fakes.FakeExecutables;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code jchaos/scripts/release.sh} (implementation guide 13.3.3) against a fake worktree with a fake {@code configure},
 * {@code make} and {@code java}: nothing is built, no network is used.
 */
class ReleaseScriptTest {

    private static final Path SCRIPT = Path.of("..", "scripts", "release.sh").toAbsolutePath().normalize();
    private static final String VERSION = "11.0.34";
    private static final String DATE = "2027-01-19";

    @TempDir
    Path dir;

    private Path workspace;
    private Path jobDir;
    private Path order;
    private FakeExecutables fakes;

    @BeforeEach
    void setUp() throws IOException {
        workspace = Files.createDirectories(dir.resolve("workspace"));
        jobDir = Files.createDirectories(dir.resolve("job"));
        order = dir.resolve("order.txt");
        fakes = FakeExecutables.in(dir);
        versionNumbers("34", DATE);
        configure(0);
        make(0, javaReporting("openjdk version \"" + VERSION + "\" " + DATE));
    }

    private void versionNumbers(String update, String date) throws IOException {
        Path file = Files.createDirectories(workspace.resolve("make/autoconf")).resolve("version-numbers");
        Files.writeString(file, """
                DEFAULT_VERSION_FEATURE=11
                DEFAULT_VERSION_INTERIM=0
                DEFAULT_VERSION_UPDATE=%s
                DEFAULT_VERSION_PATCH=0
                DEFAULT_VERSION_DATE=%s
                """.formatted(update, date));
    }

    /** The {@code configure} script of the worktree. */
    private void configure(int exitCode) throws IOException {
        Files.writeString(
                workspace.resolve("configure"),
                "echo configure >> '" + order + "'\necho 'configure output line'\nexit " + exitCode + "\n");
    }

    /** A fake {@code make} that, when it succeeds, "builds" {@code java} (the given script) into the build tree. */
    private void make(int exitCode, Path java) throws IOException {
        fakes.script(
                "make",
                "echo make >> '" + order + "'\n"
                        + "echo 'make output line'\n"
                        + "if [ " + exitCode + " -eq 0 ] && [ -n '" + java + "' ]; then\n"
                        + "  mkdir -p build/linux-x86_64-server-release/images/jdk/bin\n"
                        + "  cp '" + java + "' build/linux-x86_64-server-release/images/jdk/bin/java\n"
                        + "fi\n"
                        + "exit " + exitCode);
    }

    private Path javaReporting(String firstLine) throws IOException {
        Path java = dir.resolve("java-" + Math.abs(firstLine.hashCode()));
        Files.writeString(
                java,
                "#!/bin/bash\n"
                        + "echo '" + firstLine + "' >&2\n"
                        + "echo 'OpenJDK Runtime Environment (build fake)' >&2\n"
                        + "exit 0\n");
        Files.setPosixFilePermissions(java, PosixFilePermissions.fromString("rwxr-xr-x"));
        return java;
    }

    private Run run(Map<String, String> env) throws Exception {
        ProcessBuilder builder = new ProcessBuilder("/bin/bash", SCRIPT.toString());
        builder.environment().clear();
        builder.environment().put("PATH", fakes.bin() + ":/usr/bin:/bin");
        builder.environment().put("WORKSPACE_DIR", workspace.toString());
        builder.environment().put("JOB_DIR", jobDir.toString());
        builder.environment().put("RELEASE_VERSION", VERSION);
        builder.environment().put("RELEASE_DATE", DATE);
        builder.environment().putAll(env);
        builder.directory(dir.toFile());
        builder.redirectErrorStream(true);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("release.sh did not finish");
        }
        Path logFile = jobDir.resolve("release.log");
        List<String> log = Files.exists(logFile) ? Files.readAllLines(logFile) : List.of();
        List<String> calls = Files.exists(order) ? Files.readAllLines(order) : List.of();
        return new Run(process.exitValue(), log, calls, output);
    }

    private Run run() throws Exception {
        return run(Map.of());
    }

    private record Run(int exitCode, List<String> log, List<String> calls, String output) {
        String firstLine() {
            return log.isEmpty() ? "" : log.get(0);
        }

        String text() {
            return String.join("\n", log);
        }
    }

    @Test
    void passWritesTheResultLineFirstAndRunsConfigureThenMake() throws Exception {
        Run run = run(Map.of("GITHUB_API_KEY", "ghp_SECRETVALUE0123456789", "BOB_API_KEY", "bob-secret-value-1"));

        assertThat(run.exitCode()).isZero();
        assertThat(run.firstLine()).isEqualTo("RESULT: PASS");
        assertThat(run.calls()).containsExactly("configure", "make");
        assertThat(fakes.calls("make")).hasSize(1);
        assertThat(fakes.calls("make").get(0).args()).containsExactly("images");
        assertThat(fakes.calls("make").get(0).workingDir()).isEqualTo(workspace.toRealPath());
        assertThat(run.text())
                .contains("configure output line", "make output line", "openjdk version \"11.0.34\"")
                .doesNotContain("SECRETVALUE")
                .doesNotContain("bob-secret-value");
        assertThat(run.output()).isEmpty();
    }

    @Test
    void jobsIsPassedToMake() throws Exception {
        Run run = run(Map.of("JOBS", "4"));

        assertThat(run.exitCode()).isZero();
        assertThat(fakes.calls("make").get(0).args()).containsExactly("JOBS=4", "images");
    }

    @Test
    void aWrongUpdateIsAVersionMismatchAndNothingIsBuilt() throws Exception {
        versionNumbers("33", DATE);

        Run run = run();

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.firstLine()).isEqualTo("RESULT: FAIL VERSION_MISMATCH");
        assertThat(run.text()).contains("DEFAULT_VERSION_UPDATE=33").contains("expected DEFAULT_VERSION_UPDATE=34");
        assertThat(run.calls()).isEmpty();
    }

    @Test
    void aWrongDateIsAVersionMismatchAndNothingIsBuilt() throws Exception {
        versionNumbers("34", "2026-12-15");

        Run run = run();

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.firstLine()).isEqualTo("RESULT: FAIL VERSION_MISMATCH");
        assertThat(run.calls()).isEmpty();
    }

    @Test
    void aMissingVersionNumbersFileIsAVersionMismatch() throws Exception {
        Files.delete(workspace.resolve("make/autoconf/version-numbers"));

        Run run = run();

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.firstLine()).isEqualTo("RESULT: FAIL VERSION_MISMATCH");
        assertThat(run.calls()).isEmpty();
    }

    @Test
    void aPrefixOfTheUpdateIsNotAMatch() throws Exception {
        versionNumbers("3", DATE);

        assertThat(run().firstLine()).isEqualTo("RESULT: FAIL VERSION_MISMATCH");
    }

    @Test
    void aFailingConfigureStopsBeforeMake() throws Exception {
        configure(3);

        Run run = run();

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.firstLine()).isEqualTo("RESULT: FAIL CONFIGURE_FAILED");
        assertThat(run.text()).contains("configure output line");
        assertThat(run.calls()).containsExactly("configure");
    }

    @Test
    void aFailingMakeIsABuildFailureAndKeepsItsOutput() throws Exception {
        make(2, dir.resolve("unused"));

        Run run = run();

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.firstLine()).isEqualTo("RESULT: FAIL BUILD_FAILED");
        assertThat(run.text()).contains("make output line");
    }

    @Test
    void aBuildThatProducesNoJavaIsReported() throws Exception {
        fakes.script("make", "echo make >> '" + order + "'\nexit 0");

        Run run = run();

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.firstLine()).isEqualTo("RESULT: FAIL JAVA_MISSING");
    }

    @Test
    void aJavaThatReportsAnotherVersionFails() throws Exception {
        make(0, javaReporting("openjdk version \"11.0.33\" 2026-12-15"));

        Run run = run();

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.firstLine()).isEqualTo("RESULT: FAIL JAVA_VERSION_MISMATCH");
        assertThat(run.text()).contains("java reports '11.0.33', expected 11.0.34");
    }

    @Test
    void aJavaThatReportsAPrefixOrAnExtensionOfTheVersionFails() throws Exception {
        make(0, javaReporting("openjdk version \"11.0.3\" 2027-01-19"));
        assertThat(run().firstLine()).isEqualTo("RESULT: FAIL JAVA_VERSION_MISMATCH");

        make(0, javaReporting("openjdk version \"11.0.34.1\" 2027-01-19"));
        assertThat(run().firstLine()).isEqualTo("RESULT: FAIL JAVA_VERSION_MISMATCH");
    }

    @Test
    void aBuildSuffixAfterTheVersionIsAccepted() throws Exception {
        make(0, javaReporting("openjdk version \"11.0.34-internal\" 2027-01-19"));
        assertThat(run().firstLine()).isEqualTo("RESULT: PASS");

        make(0, javaReporting("openjdk version \"11.0.34+3-LTS\" 2027-01-19"));
        assertThat(run().firstLine()).isEqualTo("RESULT: PASS");
    }

    @Test
    void missingOrMalformedInputIsRefusedBeforeAnythingRuns() throws Exception {
        Run missing = run(Map.of("RELEASE_VERSION", ""));
        assertThat(missing.exitCode()).isEqualTo(1);
        assertThat(missing.firstLine()).isEqualTo("RESULT: FAIL BAD_INPUT");

        Run badDate = run(Map.of("RELEASE_DATE", "19/01/2027"));
        assertThat(badDate.firstLine()).isEqualTo("RESULT: FAIL BAD_INPUT");

        Run otherFeature = run(Map.of("RELEASE_VERSION", "17.0.1"));
        assertThat(otherFeature.firstLine()).isEqualTo("RESULT: FAIL BAD_INPUT");

        assertThat(missing.calls()).isEmpty();
        assertThat(otherFeature.calls()).isEmpty();
    }

    @Test
    void anUnexpectedErrorStillWritesAResultFirstAndExitsNonZero() throws Exception {
        assumeFalse("root".equals(System.getProperty("user.name")), "file permissions do not bind root");
        Path numbers = workspace.resolve("make/autoconf/version-numbers");
        Files.setPosixFilePermissions(numbers, PosixFilePermissions.fromString("---------"));
        try {
            Run run = run();

            assertThat(run.exitCode()).isNotZero();
            assertThat(run.firstLine()).isEqualTo("RESULT: FAIL SCRIPT_ERROR");
            assertThat(run.calls()).isEmpty();
        } finally {
            Files.setPosixFilePermissions(numbers, PosixFilePermissions.fromString("rw-r--r--"));
        }
    }

    @Test
    void theLogHasExactlyOneResultLine() throws Exception {
        Run run = run();

        List<String> resultLines = new ArrayList<>(run.log().stream().filter(l -> l.startsWith("RESULT:")).toList());
        assertThat(resultLines).containsExactly("RESULT: PASS");
    }
}
