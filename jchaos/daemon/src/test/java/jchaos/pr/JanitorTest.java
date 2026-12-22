package jchaos.pr;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import jchaos.config.JchaosConfig;
import jchaos.fakes.MutableClock;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.fakes.TestConfig;
import jchaos.git.GitMirrorManager;
import jchaos.git.IntakeRepository;
import jchaos.git.MirrorManager;
import jchaos.github.PullSnapshot;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.TriageVerdict;
import jchaos.store.Candidate;
import jchaos.store.Durability;
import jchaos.store.Job;
import jchaos.store.NewCandidate;
import jchaos.store.NewJob;
import jchaos.store.SqliteStateStore;
import jchaos.watch.prereq.PrerequisiteService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JanitorTest {

    private static final String SHA_BASE = "0123456789abcdef0123456789abcdef01234567";
    private static final Instant T0 = Instant.parse("2026-12-02T12:00:00Z");

    @TempDir
    Path home;

    private SqliteStateStore store;
    private MutableClock clock;
    private JchaosConfig config;
    private RecordingGitHubGateway gateway;
    private Janitor janitor;
    private ResultProcessor processor;

    @BeforeEach
    void setUp() throws IOException {
        clock = new MutableClock(T0);
        store = SqliteStateStore.open(home.resolve("state.db"), clock);
        config = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "production"));

        gateway = new RecordingGitHubGateway();
        MirrorManager mirror = new GitMirrorManager(
                home,
                "master",
                new GitMirrorManager.Remote("https://github.com/jiekang/jchaos.git", jchaos.git.GitCommand.Protocol.HTTPS),
                new GitMirrorManager.Remote("https://github.com/openjdk/jdk.git", jchaos.git.GitCommand.Protocol.HTTPS),
                Optional::empty,
                new jchaos.git.DefaultProcessRunner(clock),
                new jchaos.git.MirrorLock(),
                clock);
        IntakeRepository intake = new IntakeRepository(new jchaos.git.DefaultProcessRunner(clock), home, new jchaos.git.MirrorLock());
        PrerequisiteService prereqService = new PrerequisiteService(mirror, config);

        processor = new ResultProcessor(
                store,
                gateway,
                mirror,
                intake,
                prereqService,
                config,
                clock);

        janitor = new Janitor(store, gateway, config, clock, processor);
    }

    @AfterEach
    void tearDown() {
        if (store != null) {
            store.close();
        }
    }

    @Test
    void janitorClosesCandidateWhenPrClosedExternally() {
        String bugId = "JDK-8000010";
        Candidate cand = new Candidate(
                bugId,
                "Fix something",
                SHA_BASE,
                false,
                Optional.of(TriageVerdict.ACCEPT),
                Optional.of("reason"),
                CandidateStatus.PR_OPEN,
                OptionalInt.of(10),
                Optional.of("backport/JDK-8000010-fix"),
                OptionalInt.of(300),
                0,
                0,
                Optional.empty(),
                Optional.empty(),
                T0,
                T0);
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, cand.title(), SHA_BASE));
            w.updateCandidate(bugId, Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.PR_OPEN)
                    .setPrNumber(300)
                    .setBranch("backport/JDK-8000010-fix")
                    .setIssueNumber(10));
            w.insertJob(new NewJob("job-janitor-queued", bugId, JobKind.FIX, "fp-janitor", 1));
        });

        // PR is NOT found or closed in gateway
        janitor.runJanitorPass();

        Candidate updated = store.candidate(bugId).orElseThrow();
        assertThat(updated.status()).isEqualTo(CandidateStatus.CLOSED);
        assertThat(updated.failureReason()).contains("pr_closed_externally");

        Job cancelledJob = store.job("job-janitor-queued").orElseThrow();
        assertThat(cancelledJob.state()).isEqualTo(JobState.CANCELLED);
        assertThat(cancelledJob.failureReason()).contains("pr_closed_externally");
    }
}
