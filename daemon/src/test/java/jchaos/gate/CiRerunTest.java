package jchaos.gate;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import jchaos.config.JchaosConfig;
import jchaos.fakes.MutableClock;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.fakes.TestConfig;
import jchaos.github.OpContext;
import jchaos.github.RerunResult;
import jchaos.store.CiRun;
import jchaos.store.Durability;
import jchaos.store.SqliteStateStore;
import jchaos.watch.CiEvidence;
import jchaos.watch.CiEvidenceStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CiRerunTest {

    private static final String SHA_HEAD = "1111111111111111111111111111111111111111";
    private static final String SHA_BASE = "2222222222222222222222222222222222222222";
    private static final int PR = 101;
    private static final long RUN_ID = 9999L;
    private static final Instant T0 = Instant.parse("2026-12-02T12:00:00Z");

    @TempDir
    Path home;

    private SqliteStateStore store;
    private MutableClock clock;
    private JchaosConfig config;
    private RecordingGitHubGateway gateway;

    @BeforeEach
    void setUp() throws IOException {
        clock = new MutableClock(T0);
        store = SqliteStateStore.open(home.resolve("state.db"), clock);
        config = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "production"));
        gateway = new RecordingGitHubGateway();
    }

    @AfterEach
    void tearDown() {
        if (store != null) {
            store.close();
        }
    }

    private void record(String status) {
        store.run(Durability.NORMAL, w -> w.upsertCiRun(new CiRun(
                PR,
                SHA_HEAD,
                OptionalLong.of(RUN_ID),
                Optional.of(SHA_BASE),
                Optional.of(status),
                Optional.of("failure"),
                Optional.of("[{\"id\":1,\"name\":\"test-linux-x64-tier1\"}]"),
                T0.minusSeconds(60))));
    }

    private boolean rerun() {
        return CiRerun.rerunFailedJobs(store, gateway, config, clock, OpContext.bug("JDK-8000001"), PR, SHA_HEAD);
    }

    @Test
    void rerunsTheFailedJobsAndResetsWhatWasRecordedOfTheFailedAttempt() throws IOException {
        record("completed");
        Path log = CiTracker.failureLogFile(config, PR, SHA_HEAD);
        Files.createDirectories(log.getParent());
        Files.writeString(log, "failed");
        CiEvidenceStore evidence = new CiEvidenceStore(config);
        evidence.write(PR, SHA_HEAD, RUN_ID, new CiEvidence("log", "{}", "[]"));
        evidence.write(PR + 1, SHA_HEAD, RUN_ID, new CiEvidence("log", "{}", "[]"));

        clock.set(T0.plusSeconds(30));
        assertThat(rerun()).isTrue();

        assertThat(gateway.rerunRuns).containsExactly(RUN_ID);
        CiRun after = store.ciRun(PR, SHA_HEAD).orElseThrow();
        assertThat(after.runId()).hasValue(RUN_ID);
        assertThat(after.status()).contains("queued");
        assertThat(after.conclusion()).isEmpty();
        assertThat(after.failedJobsJson()).isEmpty();
        assertThat(after.waiverJobId()).isEmpty();
        assertThat(after.observedAt()).isEqualTo(T0.plusSeconds(30));
        assertThat(log).doesNotExist();
        assertThat(evidence.entries()).extracting(CiEvidenceStore.Entry::prNumber).containsExactly(PR + 1);
    }

    @Test
    void doesNothingWithoutACompletedRun() {
        assertThat(rerun()).isFalse();

        record("in_progress");
        assertThat(rerun()).isFalse();

        assertThat(gateway.rerunRuns).isEmpty();
        assertThat(store.ciRun(PR, SHA_HEAD).orElseThrow().status()).contains("in_progress");
    }

    @Test
    void keepsTheRecordedRunWhenGitHubCannotRerunIt() {
        record("completed");
        gateway.rerunResult = RerunResult.NOT_RERUNNABLE;

        assertThat(rerun()).isFalse();

        assertThat(gateway.rerunRuns).containsExactly(RUN_ID);
        CiRun after = store.ciRun(PR, SHA_HEAD).orElseThrow();
        assertThat(after.status()).contains("completed");
        assertThat(after.conclusion()).contains("failure");
    }
}
