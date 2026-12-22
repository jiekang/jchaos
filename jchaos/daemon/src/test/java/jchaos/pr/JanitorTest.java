package jchaos.pr;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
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
import jchaos.store.Event;
import jchaos.store.EventTypes;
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

        List<Event> statusChanges = store.eventsByType(EventTypes.STATUS_CHANGED, 0, 10);
        assertThat(statusChanges).hasSize(1);
        assertThat(statusChanges.get(0).bugId()).contains(bugId);
        assertThat(statusChanges.get(0).detailJson().orElseThrow())
                .contains("\"from\":\"" + CandidateStatus.PR_OPEN.wire() + "\"")
                .contains("\"to\":\"" + CandidateStatus.CLOSED.wire() + "\"")
                .contains("pr_closed_externally");

        List<Event> prClosed = store.eventsByType(EventTypes.PR_CLOSED, 0, 10);
        assertThat(prClosed).hasSize(1);
        assertThat(prClosed.get(0).bugId()).contains(bugId);
        assertThat(prClosed.get(0).detailJson().orElseThrow())
                .contains("\"pr\":300")
                .contains("\"reason\":\"pr_closed_externally\"");

        assertThat(store.eventsByType(EventTypes.JANITOR, 0, 10))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.bugId()).contains(bugId);
                    assertThat(e.detailJson().orElseThrow()).contains("\"action\":\"close_candidate\"", "\"pr\":300");
                });
    }

    @Test
    void janitorQueuesReviewAndEmitsJobQueuedAndStatusChanged() {
        String bugId = "JDK-8000011";
        String branch = "backport/JDK-8000011-fix";
        String head = "2222222222222222222222222222222222222222";
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, "Fix something else", SHA_BASE));
            w.updateCandidate(bugId, Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.PR_OPEN)
                    .setPrNumber(301)
                    .setBranch(branch)
                    .setIssueNumber(11));
        });
        gateway.seedPull(new PullSnapshot(
                301, "title", "body", branch, head, "master", true, false, Optional.empty(), Set.of(), T0));

        janitor.runJanitorPass();

        assertThat(store.candidate(bugId).orElseThrow().status()).isEqualTo(CandidateStatus.REVIEWING);
        Job review = store.latestJob(bugId, JobKind.REVIEW).orElseThrow();

        List<Event> queued = store.eventsByType(EventTypes.JOB_QUEUED, 0, 10);
        assertThat(queued).hasSize(1);
        assertThat(queued.get(0).bugId()).contains(bugId);
        assertThat(queued.get(0).jobId()).contains(review.jobId());
        assertThat(queued.get(0).detailJson().orElseThrow())
                .contains("\"kind\":\"review\"")
                .contains(head);

        List<Event> statusChanges = store.eventsByType(EventTypes.STATUS_CHANGED, 0, 10);
        assertThat(statusChanges).hasSize(1);
        assertThat(statusChanges.get(0).detailJson().orElseThrow())
                .contains("\"from\":\"" + CandidateStatus.PR_OPEN.wire() + "\"")
                .contains("\"to\":\"" + CandidateStatus.REVIEWING.wire() + "\"");

        assertThat(store.eventsByType(EventTypes.JANITOR, 0, 10))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.bugId()).contains(bugId);
                    assertThat(e.detailJson().orElseThrow()).contains("\"action\":\"queue_review\"", "\"pr\":301");
                });
    }

    private void seedInFlight(String bugId, String branch, int pr, CandidateStatus status) {
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, "Title " + bugId, SHA_BASE));
            w.updateCandidate(bugId, Optional.empty(), jchaos.store.CandidatePatch.status(status)
                    .setPrNumber(pr)
                    .setBranch(branch)
                    .setIssueNumber(pr - 300));
        });
    }

    private void seedPull(int pr, String branch, Instant updatedAt) {
        gateway.seedPull(new PullSnapshot(
                pr, "title", "body", branch, "3333333333333333333333333333333333333333", "master", true, false,
                Optional.empty(), Set.of(), updatedAt));
    }

    private void finishJob(String jobId, JobState from, JobState to) {
        store.run(Durability.NORMAL, w ->
                w.transitionJob(jobId, from, jchaos.store.JobPatch.to(to).setFinishedAt(T0)));
    }

    @Test
    void janitorClosesStalePrWithReasonComment() {
        String bugId = "JDK-8000012";
        String branch = "backport/JDK-8000012-fix";
        seedInFlight(bugId, branch, 312, CandidateStatus.PR_OPEN);
        seedPull(312, branch, T0.minus(java.time.Duration.ofDays(15)));

        janitor.runJanitorPass();

        Candidate updated = store.candidate(bugId).orElseThrow();
        assertThat(updated.status()).isEqualTo(CandidateStatus.CLOSED);
        assertThat(updated.failureReason()).contains("stale_pr");
        assertThat(gateway.closedPulls).containsExactly(312);
        assertThat(gateway.closeReasons.get(312)).contains("14 days", "policy.stale-pr-days");
        assertThat(store.eventsByType(EventTypes.JANITOR, 0, 10))
                .singleElement()
                .satisfies(e -> assertThat(e.detailJson().orElseThrow()).contains("\"action\":\"close_stale\"", "\"pr\":312"));
    }

    @Test
    void janitorKeepsRecentPrAndPrWithActiveJob() {
        seedInFlight("JDK-8000013", "backport/JDK-8000013-fix", 313, CandidateStatus.FIXING);
        seedPull(313, "backport/JDK-8000013-fix", T0.minus(java.time.Duration.ofDays(20)));
        store.run(Durability.NORMAL, w -> w.insertJob(new NewJob("job-live-fix", "JDK-8000013", JobKind.FIX, "fp-live", 1)));

        seedInFlight("JDK-8000014", "backport/JDK-8000014-fix", 314, CandidateStatus.PR_OPEN);
        seedPull(314, "backport/JDK-8000014-fix", T0.minus(java.time.Duration.ofDays(13)));
        store.run(Durability.NORMAL, w -> w.insertJob(new NewJob("job-live-review", "JDK-8000014", JobKind.REVIEW, "fp-live-r", 1)));

        janitor.runJanitorPass();

        assertThat(store.candidate("JDK-8000013").orElseThrow().status()).isEqualTo(CandidateStatus.FIXING);
        assertThat(store.candidate("JDK-8000014").orElseThrow().status()).isEqualTo(CandidateStatus.PR_OPEN);
        assertThat(gateway.closedPulls).isEmpty();
    }

    @Test
    void janitorResumesReviewingCandidateWhoseReviewJobWasLost() {
        String bugId = "JDK-8000015";
        String branch = "backport/JDK-8000015-fix";
        seedInFlight(bugId, branch, 315, CandidateStatus.REVIEWING);
        seedPull(315, branch, T0);

        janitor.runJanitorPass();

        assertThat(store.candidate(bugId).orElseThrow().status()).isEqualTo(CandidateStatus.REVIEWING);
        assertThat(store.latestJob(bugId, JobKind.REVIEW)).isPresent();
        assertThat(store.eventsByType(EventTypes.JANITOR, 0, 10))
                .singleElement()
                .satisfies(e -> assertThat(e.detailJson().orElseThrow()).contains("\"action\":\"queue_review\""));
        assertThat(store.eventsByType(EventTypes.STATUS_CHANGED, 0, 10)).isEmpty();
    }

    @Test
    void janitorLeavesReviewingCandidateWithSucceededReview() {
        String bugId = "JDK-8000016";
        String branch = "backport/JDK-8000016-fix";
        seedInFlight(bugId, branch, 316, CandidateStatus.REVIEWING);
        seedPull(316, branch, T0);
        store.run(Durability.NORMAL, w -> w.insertJob(new NewJob("job-done-review", bugId, JobKind.REVIEW, "fp-done-r", 1)));
        finishJob("job-done-review", JobState.QUEUED, JobState.SUCCEEDED);

        janitor.runJanitorPass();

        assertThat(store.candidate(bugId).orElseThrow().status()).isEqualTo(CandidateStatus.REVIEWING);
        assertThat(store.eventsByType(EventTypes.JANITOR, 0, 10)).isEmpty();
    }

    @Test
    void janitorResumesFixingCandidateWhoseFixJobWasLost() {
        String bugId = "JDK-8000017";
        String branch = "backport/JDK-8000017-fix";
        seedInFlight(bugId, branch, 317, CandidateStatus.FIXING);
        seedPull(317, branch, T0);
        store.run(Durability.NORMAL, w -> w.insertJob(new NewJob("job-lost-fix", bugId, JobKind.FIX, "fp-lost", 1)));
        finishJob("job-lost-fix", JobState.QUEUED, JobState.CANCELLED);

        janitor.runJanitorPass();

        assertThat(store.candidate(bugId).orElseThrow().status()).isEqualTo(CandidateStatus.PR_OPEN);
        assertThat(store.eventsByType(EventTypes.JANITOR, 0, 10))
                .singleElement()
                .satisfies(e -> assertThat(e.detailJson().orElseThrow()).contains("\"action\":\"resume_fixing\"", "\"pr\":317"));
    }

    @Test
    void janitorLeavesFixingCandidateWithSucceededFixForResultProcessor() {
        String bugId = "JDK-8000018";
        String branch = "backport/JDK-8000018-fix";
        seedInFlight(bugId, branch, 318, CandidateStatus.FIXING);
        seedPull(318, branch, T0);
        store.run(Durability.NORMAL, w -> w.insertJob(new NewJob("job-done-fix", bugId, JobKind.FIX, "fp-done", 1)));
        finishJob("job-done-fix", JobState.QUEUED, JobState.SUCCEEDED);

        janitor.runJanitorPass();

        assertThat(store.candidate(bugId).orElseThrow().status()).isEqualTo(CandidateStatus.FIXING);
    }

    @Test
    void janitorClosesOrphanBackportPrsButNotTrackedOnes() {
        String bugId = "JDK-8000019";
        String branch = "backport/JDK-8000019-fix";
        seedInFlight(bugId, branch, 319, CandidateStatus.REVIEWING);
        seedPull(319, branch, T0);
        store.run(Durability.NORMAL, w -> w.insertJob(new NewJob("job-done-r19", bugId, JobKind.REVIEW, "fp-r19", 1)));
        finishJob("job-done-r19", JobState.QUEUED, JobState.SUCCEEDED);

        // No candidate owns this PR
        seedPull(350, "backport/JDK-8999999-orphan", T0);
        // A PR that is not a backport PR is never touched
        seedPull(351, "release-prep/27.0.1", T0);

        janitor.runJanitorPass();

        assertThat(gateway.closedPulls).containsExactly(350);
        assertThat(gateway.closeReasons.get(350)).contains("no backport candidate");
        assertThat(store.eventsByType(EventTypes.JANITOR, 0, 10))
                .singleElement()
                .satisfies(e -> assertThat(e.detailJson().orElseThrow()).contains("\"action\":\"close_orphan_pr\"", "\"pr\":350"));
    }
}
