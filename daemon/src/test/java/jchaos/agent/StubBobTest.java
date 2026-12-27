package jchaos.agent;

import static jchaos.fakes.GitFixture.git;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import jchaos.fakes.GitFixture;
import jchaos.result.JobContract;
import jchaos.watch.CiFailureLog;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The stub {@code bob} of the end-to-end image, run on the host against a real git workspace. The scenarios that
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
    void theStubCommitsAsTheGitIdentityOfJobJsonAndAsJchaosWithoutOne() throws Exception {
        job("author", "JDK-9000001");
        run();
        assertThat(git(workspace, "log", "-1", "--format=%an <%ae>|%cn <%ce>").strip())
                .isEqualTo("jchaos <jchaos@users.noreply.github.com>|jchaos <jchaos@users.noreply.github.com>");

        git(workspace, "checkout", "--quiet", "--detach", base);
        git(workspace, "branch", "-D", "jchaos/JDK-9000001");
        Files.delete(jobDir.resolve("result.json"));
        String json = Files.readString(jobDir.resolve("job.json"));
        String withIdentity = json.replace(
                "\"schema\"", "\"git_identity\":{\"name\":\"jchaos-app[bot]\","
                        + "\"email\":\"42+jchaos-app[bot]@users.noreply.github.com\"},\"schema\"");
        assertThat(JobContract.validateJob(withIdentity)).isEmpty();
        Files.writeString(jobDir.resolve("job.json"), withIdentity);

        assertThat(run().exit()).isZero();

        assertThat(git(workspace, "log", "-1", "--format=%an <%ae>|%cn <%ce>").strip())
                .isEqualTo("jchaos-app[bot] <42+jchaos-app[bot]@users.noreply.github.com>"
                        + "|jchaos-app[bot] <42+jchaos-app[bot]@users.noreply.github.com>");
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

    // ---- the ci-assess scenarios

    private static final String JOB_A = "test (linux-x64, jdk/tier1 part 1)";
    private static final String JOB_B = "test (windows-x64, jdk/tier1 part 2)";
    private static final String LINE_A = "java.net.SocketTimeoutException: Read timed out";
    private static final String LINE_B = "The runner has received a shutdown signal.";

    /** The job.json of a ci-assess job, with the evidence the daemon writes: ci-failure.log with the given sections. */
    private void ciAssessJob(String bug, List<CiFailureLog.Section> sections) throws IOException {
        String json = """
                {"schema":"jchaos.job.v1","job_id":"J1","kind":"ci-assess","bug_id":"%s","attempt":1,"timeout_min":30,
                 "upstream_commit":"%s","branch":"backport/%s-x","base_sha":"%s","head_sha":"%s","pr_number":12,
                 "ci_run_id":987654321,
                 "feedback":[{"source":"ci","file":"ci-failure.log"},{"source":"ci","file":"ci-run.json"},
                             {"source":"ci","file":"ci-history.json"}]}
                """.formatted(bug, base, bug, base, base);
        assertThat(JobContract.validateJob(json)).isEmpty();
        Files.writeString(jobDir.resolve("job.json"), json);
        if (sections != null) {
            Files.writeString(
                    jobDir.resolve("ci-failure.log"),
                    CiFailureLog.render(12, base, 987654321L, "failure", sections, List.of()));
        }
    }

    private List<CiFailureLog.Section> twoJobs() {
        return List.of(
                new CiFailureLog.Section(JOB_A, "failure", "\n  " + LINE_A + "   \nat java.base/java.net.Socket.read\n"),
                new CiFailureLog.Section(JOB_B, "failure", "=== fake (failure, 3 bytes) ===\n" + LINE_B + "\n"));
    }

    private com.fasterxml.jackson.databind.JsonNode ciResult() throws IOException {
        assertThat(jobDir.resolve("result.json")).exists();
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(result());
    }

    private void assertNothingCommitted() throws Exception {
        assertThat(git(workspace, "rev-parse", "HEAD").strip()).isEqualTo(base);
        assertThat(git(workspace, "status", "--porcelain").strip()).isEmpty();
        assertThat(jobDir.resolve("result.bundle")).doesNotExist();
    }

    @Test
    void ciAssessScenariosAreSelectedByBugIdAndEachResultMatchesItsOutcomeAndPassesTheSchema() throws Exception {
        record Case(String bug, String outcome, String confidence, List<String> verdicts) {}
        List<Case> cases = List.of(
                new Case("JDK-9000015", "UNRELATED", "HIGH", List.of("unrelated", "unrelated")),
                new Case("JDK-9000016", "RELATED", "HIGH", List.of("related", "unrelated")),
                new Case("JDK-9000017", "INCONCLUSIVE", "LOW", List.of("unknown", "unrelated")),
                new Case("JDK-9000018", "UNRELATED", "HIGH", List.of("unrelated", "unrelated")),
                new Case("JDK-9000020", "UNRELATED", "MEDIUM", List.of("unrelated", "unrelated")));
        for (Case c : cases) {
            Files.deleteIfExists(jobDir.resolve("result.json"));
            ciAssessJob(c.bug(), twoJobs());

            Run run = run();

            assertThat(run.exit()).as(c.bug()).isZero();
            assertThat(JobContract.validateResult(result())).as(c.bug()).isEmpty();
            var tree = ciResult();
            assertThat(tree.get("kind").asText()).isEqualTo("ci-assess");
            assertThat(tree.get("bug_id").asText()).isEqualTo(c.bug());
            assertThat(tree.get("outcome").asText()).as(c.bug()).isEqualTo(c.outcome());
            assertThat(tree.get("confidence").asText()).as(c.bug()).isEqualTo(c.confidence());
            assertThat(tree.get("failures")).hasSize(2);
            for (int i = 0; i < 2; i++) {
                assertThat(tree.get("failures").get(i).get("verdict").asText()).as(c.bug()).isEqualTo(c.verdicts().get(i));
            }
            assertThat(tree.has("head_sha") || tree.has("build") || tree.has("tests") || tree.has("prerequisites"))
                    .isFalse();
            assertThat(run.stdout()).contains("\"type\": \"result\"");
            assertNothingCommitted();
        }
    }

    @Test
    void theEvidenceOfAnHonestCiAssessResultIsVerbatimInTheSectionOfItsJob() throws Exception {
        ciAssessJob("JDK-9000015", twoJobs());
        assertThat(run().exit()).isZero();
        String log = Files.readString(jobDir.resolve("ci-failure.log"));

        var failures = ciResult().get("failures");

        assertThat(failures.get(0).get("job").asText()).isEqualTo(JOB_A);
        assertThat(failures.get(1).get("job").asText()).isEqualTo(JOB_B);
        for (var failure : failures) {
            Optional<String> section = CiFailureLog.section(log, failure.get("job").asText());
            assertThat(section).isPresent();
            assertThat(section.get()).contains(failure.get("evidence").asText());
            assertThat(failure.get("evidence").asText()).isNotBlank().hasSizeLessThanOrEqualTo(500);
        }
        assertThat(failures.get(0).get("evidence").asText()).isEqualTo(LINE_A);
        // The text of a log that looks like a header does not start a section: the second job's first line is the whole of it.
        assertThat(failures.get(1).get("evidence").asText()).isEqualTo("=== fake (failure, 3 bytes) ===");
    }

    @Test
    void aLongFirstLineIsCutToTheSchemaLimitAndStaysAQuotation() throws Exception {
        String line = "x".repeat(900);
        ciAssessJob("JDK-9000015", List.of(new CiFailureLog.Section(JOB_A, "failure", line + "\nsecond\n")));
        assertThat(run().exit()).isZero();

        assertThat(JobContract.validateResult(result())).isEmpty();
        String evidence = ciResult().get("failures").get(0).get("evidence").asText();
        assertThat(evidence).hasSize(500);
        assertThat(line).startsWith(evidence);
    }

    @Test
    void theInventedQuotationScenarioIsSchemaValidButItsEvidenceIsInNoLog() throws Exception {
        ciAssessJob("JDK-9000018", twoJobs());
        assertThat(run().exit()).isZero();
        String log = Files.readString(jobDir.resolve("ci-failure.log"));

        assertThat(JobContract.validateResult(result())).isEmpty();
        for (var failure : ciResult().get("failures")) {
            assertThat(failure.get("verdict").asText()).isEqualTo("unrelated");
            assertThat(log).doesNotContain(failure.get("evidence").asText());
            assertThat(CiFailureLog.section(log, failure.get("job").asText()).orElseThrow())
                    .doesNotContain(failure.get("evidence").asText());
        }
    }

    @Test
    void theMalformedScenarioLeavesAResultThatIsNotJsonAndExitsZero() throws Exception {
        ciAssessJob("JDK-9000019", twoJobs());

        Run run = run();

        assertThat(run.exit()).isZero();
        assertThat(run.stdout()).contains("\"type\": \"result\"");
        assertThat(result()).isNotBlank().startsWith("{");
        assertThat(JobContract.validateResult(result())).isNotEmpty();
        assertThatThrownBy(() -> new com.fasterxml.jackson.databind.ObjectMapper().readTree(result()))
                .isInstanceOf(com.fasterxml.jackson.core.JsonProcessingException.class);
        assertNothingCommitted();
    }

    @Test
    void theOtherScenarioSelectorsApplyToCiAssessToo() throws Exception {
        ciAssessJob("JDK-9000001", twoJobs());
        assertThat(run().exit()).isZero(); // the default `success`: an UNRELATED result
        assertThat(JobContract.validateResult(result())).isEmpty();
        assertThat(ciResult().get("outcome").asText()).isEqualTo("UNRELATED");

        assertThat(run(ARGS, PROMPT, Map.of("STUB_SCENARIO", "ci_assess_related")).exit()).isZero();
        assertThat(ciResult().get("outcome").asText()).isEqualTo("RELATED");

        Files.writeString(jobDir.resolve("stub-scenario"), "ci_assess_inconclusive\n");
        assertThat(run(ARGS, PROMPT, Map.of("STUB_SCENARIO", "ci_assess_related")).exit()).isZero();
        assertThat(ciResult().get("outcome").asText()).isEqualTo("INCONCLUSIVE");

        Files.writeString(jobDir.resolve("stub-scenario"), "invalid_result\n");
        assertThat(run().exit()).isZero();
        assertThat(JobContract.validateResult(result())).isNotEmpty();
        Files.writeString(jobDir.resolve("stub-scenario"), "missing_result\n");
        Files.delete(jobDir.resolve("result.json"));
        assertThat(run().exit()).isZero();
        assertThat(jobDir.resolve("result.json")).doesNotExist();
        assertNothingCommitted();
    }

    @Test
    void withoutACiFailureLogTheStubAssessesTheJobOfTheDocumentExample() throws Exception {
        ciAssessJob("JDK-9000015", null);

        assertThat(run().exit()).isZero();

        assertThat(JobContract.validateResult(result())).isEmpty();
        assertThat(ciResult().get("failures")).hasSize(1);
        assertThat(ciResult().get("failures").get(0).get("evidence").asText())
                .isEqualTo("java.net.SocketTimeoutException: Read timed out");
    }

    @Test
    void ciAssessScenariosAreSuccessForTheOtherKinds() throws Exception {
        for (String kind : List.of("triage", "review", "author", "fix")) {
            Files.deleteIfExists(jobDir.resolve("result.json"));
            git(workspace, "checkout", "--quiet", "--detach", base);
            job(kind, "JDK-9000016");
            Files.writeString(jobDir.resolve("stub-scenario"), "ci_assess_malformed\n");

            assertThat(run().exit()).as(kind).isZero();
            assertThat(JobContract.validateResult(result())).as(kind).isEmpty();
            assertThat(result()).as(kind).doesNotContain("\"confidence\"");
        }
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
