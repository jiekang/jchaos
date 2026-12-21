package jchaos.watch;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import jchaos.config.JchaosConfig;
import jchaos.fakes.MutableClock;
import jchaos.fakes.TestConfig;
import jchaos.fakes.WireMockGitHub;
import jchaos.github.DefaultGitHubGateway;
import jchaos.model.CandidateStatus;
import jchaos.store.Candidate;
import jchaos.store.CandidatePatch;
import jchaos.store.CiRun;
import jchaos.store.Durability;
import jchaos.store.NewCandidate;
import jchaos.store.SqliteStateStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

/**
 * A GitHub stand-in (WireMock), a gateway to it, a state store and a configuration, for the tests of the CI evidence.
 * The scenario of {@link #stubFailedRun}: PR 12 on {@code backport/JDK-8000001-x}, head {@link #HEAD}, whose run 987
 * failed in {@code test-linux-x64} and {@code test-windows-x64}.
 */
abstract class CiEvidenceTestBase {

    static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");
    static final int PR = 12;
    static final long RUN = 987;
    static final String HEAD = "1".repeat(40);
    static final String BASE = "b".repeat(40);
    static final String BRANCH = "backport/JDK-8000001-x";
    static final String BUG = "JDK-8000001";
    static final String LINUX = "test-linux-x64";
    static final String WINDOWS = "test-windows-x64";

    @TempDir
    java.nio.file.Path home;

    WireMockGitHub github;
    SqliteStateStore store;
    MutableClock clock;
    JchaosConfig config;
    DefaultGitHubGateway gateway;

    @BeforeEach
    void openFixture() {
        github = new WireMockGitHub();
        clock = new MutableClock(NOW);
        store = SqliteStateStore.open(home.resolve("state.db"), clock);
        configure(Map.of());
    }

    @AfterEach
    void closeFixture() {
        github.close();
        store.close();
    }

    /** Replaces the configuration (and the gateway built from it). */
    void configure(Map<String, String> overrides) {
        config = TestConfig.of(home, overrides);
        gateway = github.gateway(config, store, clock);
    }

    /** The failed run of the scenario, as {@code ci_runs} has it. */
    static CiRun failedRun(String failedJobsJson) {
        return new CiRun(
                PR,
                HEAD,
                OptionalLong.of(RUN),
                Optional.of(BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of(failedJobsJson),
                NOW);
    }

    static CiRun failedRun() {
        return failedRun("[\"" + LINUX + "\",\"" + WINDOWS + "\"]");
    }

    /** A candidate whose PR 12 is open (status {@code REVIEWING}) on {@link #BRANCH}. */
    Candidate openCandidate() {
        store.run(Durability.NORMAL, w -> w.insertCandidate(new NewCandidate(BUG, "title", "a".repeat(40))));
        store.run(
                Durability.NORMAL,
                w -> w.updateCandidate(
                        BUG,
                        Optional.empty(),
                        CandidatePatch.status(CandidateStatus.REVIEWING).setBranch(BRANCH).setPrNumber(PR)));
        return store.candidate(BUG).orElseThrow();
    }

    void setStatus(CandidateStatus status) {
        store.run(Durability.NORMAL, w -> w.updateCandidate(BUG, Optional.empty(), CandidatePatch.status(status)));
    }

    /**
     * Stubs run 987: jobs {@code build-linux-x64} (success), the two failed ones, and {@code test-macos-x64}
     * (success), a log for each failed job, and the tip of the base branch.
     */
    void stubFailedRun() {
        github.branch("master", BASE);
        github.jobs(RUN, "4001|build-linux-x64|success", "4002|" + LINUX + "|failure", "4003|" + WINDOWS + "|failure",
                "4004|test-macos-x64|success");
        github.log(4002, "linux: java.lang.AssertionError in LinuxTest\n");
        github.log(4003, "windows: timeout in WindowsTest\n");
    }

    /**
     * A history run on another ref whose head does not contain the PR's commits: comparing it with the PR head gives
     * a merge base that the base branch has already.
     */
    void stubCleanHistoryRun(long runId, String sha, String... jobs) {
        String mergeBase = "c".repeat(40);
        github.compare(HEAD, sha, "diverged", mergeBase);
        github.compare(BASE, mergeBase, "behind", mergeBase);
        github.jobs(runId, jobs);
    }
}
