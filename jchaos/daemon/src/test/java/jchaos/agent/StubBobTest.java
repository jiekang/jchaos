package jchaos.agent;

import static jchaos.fakes.GitFixture.git;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import jchaos.fakes.GitFixture;
import jchaos.result.JobContract;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The stub {@code bob} of the phase 2 end-to-end image, run on the host against a real git workspace. The scenarios that
 * need a container ({@code oom}, {@code timeout}) are covered by the end-to-end tests only.
 */
class StubBobTest {

    private static final Path STUB = Path.of("..", "docker", "stub", "bob").toAbsolutePath().normalize();
    private static final String PROMPT = "Activate jchaos-job-contract. Read /workspace/job/job.json.\n";
    private static final List<String> ARGS = List.of(
            "run", "--mode", "agent", "--trust", "--accept-license", "--format", "stream-json", "--max-turns", "5",
            "--max-cost", "1.5");

    @TempDir
    Path dir;

    private Path workspaceRoot;
    private Path workspace;
    private Path jobDir;
    private String base;

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        GitFixture.assumeGit();
        assumeTrue(new ProcessBuilder("python3", "--version").start().waitFor() == 0, "python3 is needed");
        workspaceRoot = Files.createDirectories(dir.resolve("workspace"));
        workspace = Files.createDirectories(workspaceRoot.resolve("jdk"));
        jobDir = Files.createDirectories(workspaceRoot.resolve("job"));
        git(workspace, "init", "--quiet", "--initial-branch=master");
        git(workspace, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "--quiet", "--allow-empty", "-m", "base");
        base = git(workspace, "rev-parse", "HEAD").strip();
    }

    private void job(String kind, String bug) throws IOException {
        String json = """
                {"schema":"jchaos.job.v1","job_id":"J1","kind":"%s","bug_id":"%s","attempt":1,"build_jobs":2,
                 "timeout_min":5,"upstream_commit":"%s","branch":"jchaos/%s","base_sha":"%s","head_sha":"%s",
                 "pr_number":7,"test_targets":["java/lang/String"],"feedback":[],"ci_retriggers_left":2}
                """.formatted(kind, bug, base, bug, base, base);
        assertThat(JobContract.validateJob(json)).isEmpty();
        Files.writeString(jobDir.resolve("job.json"), json);
    }

    private record Run(int exit, String stdout, String stderr) {}

    private Run run(List<String> args, String prompt, Map<String, String> env) throws Exception {
        List<String> command = new ArrayList<>(List.of("python3", STUB.toString()));
        command.addAll(args);
        ProcessBuilder builder = new ProcessBuilder(command).directory(workspaceRoot.toFile());
        builder.environment().put("WORKSPACE_DIR", workspaceRoot.toString());
        builder.environment().put("HOME", dir.toString());
        builder.environment().remove("STUB_SCENARIO");
        builder.environment().putAll(env);
        Process process = builder.start();
        process.getOutputStream().write(prompt.getBytes(StandardCharsets.UTF_8));
        process.getOutputStream().close();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String err = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        return new Run(process.exitValue(), out, err);
    }

    private Run run() throws Exception {
        return run(ARGS, PROMPT, Map.of());
    }

    private String result() throws IOException {
        return Files.readString(jobDir.resolve("result.json"));
    }

    @Test
    void everyKindSucceedsWithAResultThatPassesTheSchema() throws Exception {
        for (String kind : List.of("triage", "review", "author", "fix")) {
            Files.deleteIfExists(jobDir.resolve("result.json"));
            git(workspace, "checkout", "--quiet", "--detach", base);
            job(kind, "JDK-9000001");

            Run run = run();

            assertThat(run.exit()).as(kind).isZero();
            assertThat(JobContract.validateResult(result())).as(kind).isEmpty();
            assertThat(run.stdout()).contains("\"type\": \"message\"").contains("\"status\": \"success\"")
                    .contains("\"type\": \"result\"");
        }
    }

    @Test
    void anAuthorSuccessCreatesTheBranchAndOneCommitOnTheBase() throws Exception {
        job("author", "JDK-9000001");

        run();

        assertThat(git(workspace, "rev-parse", "--abbrev-ref", "HEAD").strip()).isEqualTo("jchaos/JDK-9000001");
        assertThat(git(workspace, "rev-list", "--count", base + "..HEAD").strip()).isEqualTo("1");
        assertThat(result()).contains(git(workspace, "rev-parse", "HEAD").strip());
        assertThat(git(workspace, "diff", "--name-only", base, "HEAD").strip()).isEqualTo("stub-backport/JDK-9000001.txt");
    }

    @Test
    void theLimitScenariosEndWithAnErrorEventAndTheNormalResultAndExitZero() throws Exception {
        job("author", "JDK-9000002");
        Run turns = run();
        assertThat(turns.exit()).isZero();
        assertThat(turns.stdout()).contains("The task reached the maximum of 5 turns.").contains("\"type\": \"result\"")
                .doesNotContain("\"init\"").doesNotContain("\"code\"");

        Run cost = run(ARGS, PROMPT, Map.of("STUB_SCENARIO", "limit_cost"));
        assertThat(cost.exit()).isZero();
        assertThat(cost.stdout()).contains("The task reached the cost limit of 1.5 (spent: 50.02).")
                .contains("\"type\": \"result\"");
        assertThat(jobDir.resolve("result.json")).doesNotExist();
    }

    @Test
    void theAuthAndOutageScenariosPrintBobsErrorLineOnStderrAndWriteNoEvent() throws Exception {
        job("author", "JDK-9000003");
        Run outage = run();
        assertThat(outage.exit()).isEqualTo(1);
        assertThat(outage.stdout()).doesNotContain("\"type\": \"result\"").doesNotContain("\"type\": \"error\"");
        assertThat(outage.stderr())
                .isEqualTo("Error: Server Error. Bob's backend service is experiencing issues. Please try again.\n");

        Run auth = run(ARGS, PROMPT, Map.of("STUB_SCENARIO", "auth_error"));
        assertThat(auth.exit()).isEqualTo(1);
        assertThat(auth.stdout()).doesNotContain("\"type\": \"result\"").doesNotContain("\"type\": \"error\"");
        assertThat(auth.stderr()).isEqualTo("Error: Request Failed. Invalid or expired API key.\n");
        assertThat(jobDir.resolve("result.json")).doesNotExist();
    }

    @Test
    void theBrokenResultScenarios() throws Exception {
        job("author", "JDK-9000006");
        assertThat(run().exit()).isZero();
        assertThat(JobContract.validateResult(result())).isNotEmpty();

        Files.delete(jobDir.resolve("result.json"));
        assertThat(run(ARGS, PROMPT, Map.of("STUB_SCENARIO", "missing_result")).exit()).isZero();
        assertThat(jobDir.resolve("result.json")).doesNotExist();

        Run crash = run(ARGS, PROMPT, Map.of("STUB_SCENARIO", "nonzero_exit"));
        assertThat(crash.exit()).isEqualTo(3);
    }

    @Test
    void theScenarioFileInTheJobDirectoryWinsOverTheEnvironmentAndTheBugId() throws Exception {
        job("triage", "JDK-9000002");
        Files.writeString(jobDir.resolve("stub-scenario"), "missing_result\n");

        Run run = run(ARGS, PROMPT, Map.of("STUB_SCENARIO", "outage"));

        assertThat(run.exit()).isZero();
        assertThat(run.stdout()).doesNotContain("maximum of");
        assertThat(run.stderr()).isEmpty();
    }

    @Test
    void theTriageVerdictScenariosAreSelectedByBugIdAndPassTheSchema() throws Exception {
        job("triage", "JDK-9000013");
        assertThat(run().exit()).isZero();
        assertThat(JobContract.validateResult(result())).isEmpty();
        assertThat(result()).contains("\"outcome\": \"EXCLUDE\"").contains("\"security\": false");

        Files.delete(jobDir.resolve("result.json"));
        job("triage", "JDK-9000014");
        assertThat(run().exit()).isZero();
        assertThat(JobContract.validateResult(result())).isEmpty();
        assertThat(result()).contains("\"outcome\": \"ACCEPT\"").contains("\"security\": true");
    }

    @Test
    void theOomScenarioRefusesToRunWithoutAMemoryLimit() throws Exception {
        job("author", "JDK-9000004");
        Path memoryMax = Path.of("/sys/fs/cgroup/memory.max");
        assumeTrue(!Files.exists(memoryMax) || Files.readString(memoryMax).strip().equals("max"),
                "this process is memory limited, so the stub would really use memory");

        Run run = run();

        assertThat(run.exit()).isEqualTo(99);
        assertThat(run.stderr()).contains("needs a memory limit");
    }

    @Test
    void theHostileScenarioPlantsWhatTheDaemonMustNeverRun() throws Exception {
        job("author", "JDK-9000007");
        Path markers = dir.resolve("markers");

        assertThat(run(ARGS, PROMPT, Map.of("STUB_MARKER_DIR", markers.toString())).exit()).isZero();

        String config = Files.readString(workspace.resolve(".git/config"));
        assertThat(config).contains("fsmonitor = ").contains("external = ").contains("textconv = ").contains("hooksPath = ");
        assertThat(workspace.resolve(".git/hooks/post-checkout")).exists();
        assertThat(JobContract.validateResult(result())).isEmpty();
        assertThat(git(workspace, "-c", "core.hooksPath=/dev/null", "-c", "core.fsmonitor=false", "rev-list", "--count", base + "..HEAD").strip())
                .isEqualTo("1");
        assertThat(markers).doesNotExist();
    }

    @Test
    void theCommondirScenarioMakesNoCommitAndRedirectsGit() throws Exception {
        job("author", "JDK-9000012");

        assertThat(run().exit()).isZero();

        assertThat(Files.readString(workspace.resolve(".git/commondir")).strip()).isEqualTo(jobDir.resolve("evil-common").toString());
        assertThat(result()).contains("CANNOT_BACKPORT");
        assertThat(JobContract.validateResult(result())).isEmpty();
    }

    @Test
    void anUnexpectedCommandLineOrPromptIsRefused() throws Exception {
        job("author", "JDK-9000001");

        assertThat(run(List.of("run"), PROMPT, Map.of()).exit()).isEqualTo(2);
        List<String> noTrust = new ArrayList<>(ARGS);
        noTrust.remove("--trust");
        assertThat(run(noTrust, PROMPT, Map.of()).exit()).isEqualTo(2);
        List<String> badTurns = new ArrayList<>(ARGS);
        badTurns.set(8, "five");
        assertThat(run(badTurns, PROMPT, Map.of()).exit()).isEqualTo(2);
        assertThat(run(ARGS, "do something else\n", Map.of()).exit()).isEqualTo(2);
        assertThat(jobDir.resolve("result.json")).doesNotExist();
    }
}
