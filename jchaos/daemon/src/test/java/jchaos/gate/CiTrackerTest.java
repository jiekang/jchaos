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
}
