package jchaos.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import jchaos.fakes.WireMockGitHub;
import jchaos.github.GitHubUnavailableException;
import org.junit.jupiter.api.Test;

class CiEvidenceCollectorTest extends CiEvidenceTestBase {

    private static final String SHA_A = "a".repeat(40);
    private static final String SHA_D = "d".repeat(40);
    private static final String SHA_E = "e".repeat(40);
    private static final String SHA_F = "f".repeat(40);
    private static final String SHA_2 = "2".repeat(40);
    private static final String SHA_3 = "3".repeat(40);

    private final ObjectMapper json = new ObjectMapper();

    private CiEvidence collect() {
        return new CiEvidenceCollector(gateway, config).collect(failedRun(), BRANCH, Optional.of(BASE));
    }

    /**
     * Completed runs of the workflow, newest first: two on other refs without the PR's commits (901, 906), one that
     * contains them (902), one on master, one on the PR's own branch, one that GitHub cannot compare.
     */
    private void stubHistory() {
        github.completed(
                100,
                "901|backport/other|" + SHA_A,
                "902|release/11.0.34|" + SHA_D,
                "903|master|" + SHA_F,
                "904|" + BRANCH + "|" + "4".repeat(40),
                "905|backport/third|" + SHA_2,
                "906|release-prep/11.0.34|" + SHA_3);
        stubCleanHistoryRun(901, SHA_A, "5001|build-linux-x64|success", "5002|" + LINUX + "|success", "5003|" + WINDOWS + "|failure");
        // 902 shares a commit with the PR: the merge base is not in the base branch.
        github.compare(HEAD, SHA_D, "diverged", SHA_E);
        github.compare(BASE, SHA_E, "diverged", SHA_E);
        github.jobs(902, "5101|" + LINUX + "|success");
        github.json(WireMockGitHub.REPO + "/compare/" + HEAD + "..." + SHA_2 + "?per_page=1", 404, "");
        github.jobs(905, "5501|" + LINUX + "|success");
        stubCleanHistoryRun(906, SHA_3, "5601|" + LINUX + "|failure", "5602|" + WINDOWS + "|failure");
    }

    private JsonNode runsOf(JsonNode history, String job) {
        for (JsonNode entry : history.get("jobs")) {
            if (job.equals(entry.get("job").asText())) {
                return entry.get("runs");
            }
        }
        throw new AssertionError("no history of " + job);
    }

    @Test
    void failedSetHasTheLogsOfTheFailedJobsAndEveryJobOfTheRun() throws IOException {
        stubFailedRun();
        stubHistory();

        CiEvidence evidence = collect();

        assertThat(CiFailureLog.section(evidence.failureLog(), LINUX)).contains("linux: java.lang.AssertionError in LinuxTest\n");
        assertThat(CiFailureLog.section(evidence.failureLog(), WINDOWS)).contains("windows: timeout in WindowsTest\n");
        assertThat(CiFailureLog.section(evidence.failureLog(), "test-macos-x64")).isEmpty();
        assertThat(evidence.failureLog()).startsWith("CI run 987 of PR #12 at " + HEAD + " concluded failure.\n");

        JsonNode run = json.readTree(evidence.runJson());
        assertThat(run.get("run_id").asLong()).isEqualTo(RUN);
        assertThat(run.get("pr_number").asInt()).isEqualTo(PR);
        assertThat(run.get("head_sha").asText()).isEqualTo(HEAD);
        assertThat(run.get("base_sha").asText()).isEqualTo(BASE);
        assertThat(run.get("conclusion").asText()).isEqualTo("failure");
        assertThat(run.get("jobs")).hasSize(4);
        assertThat(run.get("jobs").get(1).get("name").asText()).isEqualTo(LINUX);
        assertThat(run.get("jobs").get(1).get("conclusion").asText()).isEqualTo("failure");
    }

    @Test
    void aJobLogOverTheCapIsCutToItsLast200KiB() {
        stubFailedRun();
        stubHistory();
        github.log(4002, "a".repeat(100 * 1024) + "b".repeat(CiFailureLog.MAX_JOB_BYTES));

        String section = CiFailureLog.section(collect().failureLog(), LINUX).orElseThrow();

        assertThat(section.getBytes(StandardCharsets.UTF_8)).hasSize(CiFailureLog.MAX_JOB_BYTES);
        assertThat(section).isEqualTo("b".repeat(CiFailureLog.MAX_JOB_BYTES));
    }

    @Test
    void failedJobsBeyondTheWaiverLimitAreNamedButNotLogged() {
        configure(Map.of("jchaos.ci.waiver.max-failed-jobs", "1"));
        stubFailedRun();
        stubHistory();

        String log = collect().failureLog();

        assertThat(CiFailureLog.section(log, LINUX)).isPresent();
        assertThat(CiFailureLog.section(log, WINDOWS)).isEmpty();
        assertThat(log).contains("Failed jobs not included (more failed than an assessment covers): " + WINDOWS);
    }

    @Test
    void historyWithAFlakyJobHasBothConclusionsOfTheJobOnOtherRefs() throws IOException {
        stubFailedRun();
        stubHistory();

        JsonNode history = json.readTree(collect().historyJson());

        JsonNode linux = runsOf(history, LINUX);
        assertThat(linux).hasSize(2);
        assertThat(linux.get(0).get("run_id").asLong()).isEqualTo(901);
        assertThat(linux.get(0).get("ref").asText()).isEqualTo("backport/other");
        assertThat(linux.get(0).get("head_sha").asText()).isEqualTo(SHA_A);
        assertThat(linux.get(0).get("conclusion").asText()).isEqualTo("success");
        assertThat(linux.get(1).get("run_id").asLong()).isEqualTo(906);
        assertThat(linux.get(1).get("conclusion").asText()).isEqualTo("failure");
    }

    @Test
    void historyWithAPreExistingFailureHasTheJobFailingOnEveryOtherRef() throws IOException {
        stubFailedRun();
        stubHistory();

        JsonNode history = json.readTree(collect().historyJson());

        JsonNode windows = runsOf(history, WINDOWS);
        assertThat(windows).hasSize(2);
        assertThat(windows).allSatisfy(entry -> assertThat(entry.get("conclusion").asText()).isEqualTo("failure"));
        assertThat(history.get("run_id").asLong()).isEqualTo(RUN);
        assertThat(history.get("history_runs").asInt()).isEqualTo(10);
    }

    @Test
    void historyLeavesOutTheRunsThatContainThePrCommitsOrAreOnOtherKindsOfRef() throws IOException {
        stubFailedRun();
        stubHistory();

        JsonNode history = json.readTree(collect().historyJson());

        assertThat(history.get("runs_considered").asInt()).isEqualTo(2);
        for (JsonNode entry : history.get("jobs")) {
            for (JsonNode run : entry.get("runs")) {
                // 902 contains the PR, 903 is master, 904 is the PR's branch, 905 cannot be compared
                assertThat(run.get("run_id").asLong()).isIn(901L, 906L);
            }
        }
        assertThat(github.requests(WireMockGitHub.REPO + "/actions/runs/902/jobs?per_page=100")).isZero();
        assertThat(github.requests(WireMockGitHub.REPO + "/actions/runs/903/jobs?per_page=100")).isZero();
        assertThat(github.requests(WireMockGitHub.REPO + "/actions/runs/904/jobs?per_page=100")).isZero();
        assertThat(github.requests(WireMockGitHub.REPO + "/actions/runs/905/jobs?per_page=100")).isZero();
    }

    @Test
    void historyRunsLimitsHowManyRunsAreKept() throws IOException {
        configure(Map.of("jchaos.ci.history-runs", "1"));
        stubFailedRun();
        stubHistory();

        JsonNode history = json.readTree(collect().historyJson());

        assertThat(history.get("history_runs").asInt()).isEqualTo(1);
        assertThat(history.get("runs_considered").asInt()).isEqualTo(1);
        assertThat(runsOf(history, LINUX)).hasSize(1);
        assertThat(runsOf(history, LINUX).get(0).get("run_id").asLong()).isEqualTo(901);
    }

    @Test
    void anUnreadableJobLogIsAnErrorAndNothingIsReturned() {
        stubFailedRun();
        stubHistory();
        github.json(WireMockGitHub.REPO + "/actions/jobs/4003/logs", 500, "");

        assertThatThrownBy(this::collect).isInstanceOf(GitHubUnavailableException.class);
    }

    @Test
    void aGitHubErrorWhileComparingIsAnErrorAndNotAnEmptyHistory() {
        stubFailedRun();
        stubHistory();
        github.json(WireMockGitHub.REPO + "/compare/" + HEAD + "..." + SHA_A + "?per_page=1", 500, "");

        assertThatThrownBy(this::collect).isInstanceOf(GitHubUnavailableException.class);
    }

    @Test
    void aGitHubErrorListingTheRunsIsAnError() {
        stubFailedRun();
        github.json(WireMockGitHub.WORKFLOW_RUNS + "?status=completed&event=push&per_page=100", 500, "");

        assertThatThrownBy(this::collect).isInstanceOf(GitHubUnavailableException.class);
    }

    @Test
    void aFailedJobThatGitHubDoesNotListIsAnError() {
        stubFailedRun();
        stubHistory();
        github.jobs(RUN, "4001|build-linux-x64|success", "4002|" + LINUX + "|failure");

        assertThatThrownBy(this::collect).isInstanceOf(GitHubUnavailableException.class);
    }

    @Test
    void aRunWithoutFailedJobsCannotBeCollected() {
        CiEvidenceCollector collector = new CiEvidenceCollector(gateway, config);

        assertThatThrownBy(() -> collector.collect(failedRun("[]"), BRANCH, Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void failedJobsReadsTheJsonArrayOfTheRunAndToleratesGarbage() {
        assertThat(CiEvidenceCollector.failedJobs(failedRun())).containsExactly(LINUX, WINDOWS);
        assertThat(CiEvidenceCollector.failedJobs(failedRun("not json"))).isEmpty();
    }
}
