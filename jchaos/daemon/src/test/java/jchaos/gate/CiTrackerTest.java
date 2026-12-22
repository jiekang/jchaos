package jchaos.gate;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import jchaos.config.JchaosConfig;
import jchaos.fakes.MutableClock;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.fakes.TestConfig;
import jchaos.github.WorkflowJob;
import jchaos.github.WorkflowRun;
import jchaos.store.CiRun;
import jchaos.store.SqliteStateStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CiTrackerTest {

    private static final String SHA_HEAD = "1111111111111111111111111111111111111111";
    private static final String SHA_BASE = "2222222222222222222222222222222222222222";
    private static final Instant T0 = Instant.parse("2026-12-02T12:00:00Z");

    @TempDir
    Path home;

    private SqliteStateStore store;
    private MutableClock clock;
    private JchaosConfig config;
    private RecordingGitHubGateway gateway;
    private CiTracker tracker;

    @BeforeEach
    void setUp() throws IOException {
        clock = new MutableClock(T0);
        store = SqliteStateStore.open(home.resolve("state.db"), clock);
        config = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "production"));

        gateway = new RecordingGitHubGateway();
        tracker = new CiTracker(store, gateway, config, clock);
    }

    @AfterEach
    void tearDown() {
        if (store != null) {
            store.close();
        }
    }

    @Test
    void pollsSuccessfulRunAndUpsertsCiRun() {
        int prNumber = 101;
        long runId = 9999L;

        WorkflowRun run = new WorkflowRun(
                runId,
                "OpenJDK GHA Sanity Checks",
                SHA_HEAD,
                "backport/JDK-8000001-fix",
                "completed",
                Optional.of("success"),
                T0);
        gateway.workflowRunsMap.put(SHA_HEAD, List.of(run));

        List<WorkflowJob> jobs = List.of(
                new WorkflowJob(1L, "build-linux-x64", "completed", Optional.of("success")),
                new WorkflowJob(2L, "test-linux-x64-tier1", "completed", Optional.of("success")));
        gateway.workflowJobsMap.put(runId, jobs);

        Optional<CiRun> ciRunOpt = tracker.pollCi(prNumber, SHA_HEAD);
        assertThat(ciRunOpt).isPresent();

        CiRun ciRun = ciRunOpt.get();
        assertThat(ciRun.prNumber()).isEqualTo(prNumber);
        assertThat(ciRun.headSha()).isEqualTo(SHA_HEAD);
        assertThat(ciRun.runId()).hasValue(runId);
        assertThat(ciRun.status()).contains("completed");
        assertThat(ciRun.conclusion()).contains("success");
        assertThat(ciRun.failedJobsJson()).isEmpty();

        // Check SQLite
        Optional<CiRun> stored = store.ciRun(prNumber, SHA_HEAD);
        assertThat(stored).isPresent();
        assertThat(stored.get().conclusion()).contains("success");
    }

    @Test
    void recordsCiRunObservedOnlyWhenTheRunChanges() {
        int prNumber = 103;
        long runId = 7777L;
        store.run(jchaos.store.Durability.NORMAL, w -> {
            w.insertCandidate(new jchaos.store.NewCandidate("JDK-8000003", "Fix", SHA_HEAD));
            w.updateCandidate("JDK-8000003", Optional.empty(), jchaos.store.CandidatePatch.create().setPrNumber(prNumber));
        });
        gateway.workflowRunsMap.put(SHA_HEAD, List.of(
                new WorkflowRun(runId, "CI", SHA_HEAD, "backport/JDK-8000003-fix", "in_progress", Optional.empty(), T0)));
        gateway.workflowJobsMap.put(runId, List.of());

        tracker.pollCi(prNumber, SHA_HEAD);
        tracker.pollCi(prNumber, SHA_HEAD);

        assertThat(store.eventsByType(jchaos.store.EventTypes.CI_RUN_OBSERVED, 0, 10)).hasSize(1);

        gateway.workflowRunsMap.put(SHA_HEAD, List.of(
                new WorkflowRun(runId, "CI", SHA_HEAD, "backport/JDK-8000003-fix", "completed", Optional.of("failure"), T0)));
        gateway.workflowJobsMap.put(runId, List.of(
                new WorkflowJob(20L, "test-linux-x64-tier1", "completed", Optional.of("failure"))));
        tracker.pollCi(prNumber, SHA_HEAD);

        assertThat(store.eventsByType(jchaos.store.EventTypes.CI_RUN_OBSERVED, 0, 10))
                .hasSize(2)
                .last()
                .satisfies(e -> {
                    assertThat(e.bugId()).contains("JDK-8000003");
                    assertThat(e.detailJson().orElseThrow()).contains(
                            "\"head_sha\":\"" + SHA_HEAD + "\"",
                            "\"run_id\":" + runId,
                            "\"conclusion\":\"failure\"",
                            "\"failed_jobs\":[\"test-linux-x64-tier1\"]");
                });
    }

    @Test
    void pollsFailedRunAndSavesFailureLog() {
        int prNumber = 102;
        long runId = 8888L;

        WorkflowRun run = new WorkflowRun(
                runId,
                "OpenJDK GHA Sanity Checks",
                SHA_HEAD,
                "backport/JDK-8000002-fix",
                "completed",
                Optional.of("failure"),
                T0);
        gateway.workflowRunsMap.put(SHA_HEAD, List.of(run));

        List<WorkflowJob> jobs = List.of(
                new WorkflowJob(10L, "build-linux-x64", "completed", Optional.of("success")),
                new WorkflowJob(11L, "test-linux-x64-tier1", "completed", Optional.of("failure")));
        gateway.workflowJobsMap.put(runId, jobs);
        gateway.jobLogsMap.put(11L, "TEST FAILED: java.lang.AssertionError");

        Optional<CiRun> ciRunOpt = tracker.pollCi(prNumber, SHA_HEAD);
        assertThat(ciRunOpt).isPresent();

        CiRun ciRun = ciRunOpt.get();
        assertThat(ciRun.conclusion()).contains("failure");
        assertThat(ciRun.failedJobsJson()).isPresent();
        assertThat(ciRun.failedJobsJson().get()).contains("test-linux-x64-tier1");

        Optional<String> log = tracker.readFailureLog(prNumber, SHA_HEAD);
        assertThat(log).isPresent();
        assertThat(log.get()).contains("TEST FAILED: java.lang.AssertionError");
    }

    @Test
    void populatesBaseShaInCiRun() {
        int prNumber = 104;
        long runId = 6666L;

        WorkflowRun run = new WorkflowRun(
                runId,
                "OpenJDK GHA Sanity Checks",
                SHA_HEAD,
                "backport/JDK-8000004-fix",
                "completed",
                Optional.of("success"),
                T0);
        gateway.workflowRunsMap.put(SHA_HEAD, List.of(run));
        gateway.workflowJobsMap.put(runId, List.of(
                new WorkflowJob(1L, "build", "completed", Optional.of("success"))));

        Optional<CiRun> ciRunOpt = tracker.pollCi(prNumber, SHA_HEAD, Optional.of(SHA_BASE));
        assertThat(ciRunOpt).isPresent();
        assertThat(ciRunOpt.get().baseSha()).contains(SHA_BASE);

        Optional<CiRun> stored = store.ciRun(prNumber, SHA_HEAD);
        assertThat(stored).isPresent();
        assertThat(stored.get().baseSha()).contains(SHA_BASE);
    }

    @Test
    void usesEtagToReturnCachedRunOnNotModified() {
        int prNumber = 105;
        long runId = 5555L;

        WorkflowRun run = new WorkflowRun(
                runId,
                "OpenJDK GHA Sanity Checks",
                SHA_HEAD,
                "backport/JDK-8000005-fix",
                "in_progress",
                Optional.empty(),
                T0);
        gateway.workflowRunsMap.put(SHA_HEAD, List.of(run));
        gateway.workflowJobsMap.put(runId, List.of());

        Optional<CiRun> first = tracker.pollCi(prNumber, SHA_HEAD);
        assertThat(first).isPresent();
        assertThat(store.syncState("ci_etag:" + SHA_HEAD)).isPresent();

        // Second call with same ETag returns 304, cached run returned
        Optional<CiRun> second = tracker.pollCi(prNumber, SHA_HEAD);
        assertThat(second).isPresent();
        assertThat(second.get().runId()).hasValue(runId);
    }

    @Test
    void doesNotRedownloadFailureLogWhenAlreadyCached() {
        int prNumber = 106;
        long runId = 4444L;

        WorkflowRun run = new WorkflowRun(
                runId,
                "OpenJDK GHA Sanity Checks",
                SHA_HEAD,
                "backport/JDK-8000006-fix",
                "completed",
                Optional.of("failure"),
                T0);
        gateway.workflowRunsMap.put(SHA_HEAD, List.of(run));
        gateway.workflowJobsMap.put(runId, List.of(
                new WorkflowJob(30L, "test-job", "completed", Optional.of("failure"))));
        gateway.jobLogsMap.put(30L, "Initial failure log content");

        tracker.pollCi(prNumber, SHA_HEAD);
        assertThat(tracker.readFailureLog(prNumber, SHA_HEAD)).contains("Initial failure log content");

        // Change the log content in gateway to ensure tracker does not re-download
        gateway.jobLogsMap.put(30L, "Changed log content");
        tracker.pollCi(prNumber, SHA_HEAD);
        assertThat(tracker.readFailureLog(prNumber, SHA_HEAD)).contains("Initial failure log content");
    }
}
