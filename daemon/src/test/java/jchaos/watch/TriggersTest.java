package jchaos.watch;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.TriageVerdict;
import jchaos.result.JobResult;
import jchaos.result.Outcome;
import jchaos.store.Candidate;
import jchaos.store.CandidatePrerequisite;
import jchaos.store.CiRun;
import jchaos.store.NewJob;
import jchaos.watch.triggers.T11ApproveTrigger;
import jchaos.watch.triggers.T12MergeTrigger;
import jchaos.watch.triggers.T14CiUnavailableTrigger;
import jchaos.watch.triggers.T2AuthorTrigger;
import jchaos.watch.triggers.T4ReviewTrigger;
import jchaos.watch.triggers.T5FixReviewTrigger;
import jchaos.watch.triggers.T7MergeDriftTrigger;
import jchaos.watch.triggers.T8CiFailureTrigger;
import org.junit.jupiter.api.Test;

class TriggersTest {

    private static final String SHA_A = "a".repeat(40);
    private static final String SHA_B = "b".repeat(40);
    private static final Instant T0 = Instant.parse("2026-12-02T12:00:00Z");

    private Candidate candidate(String bugId, CandidateStatus status) {
        return new Candidate(
                bugId,
                "Title " + bugId,
                SHA_A,
                false,
                Optional.of(TriageVerdict.ACCEPT),
                Optional.of("reason"),
                status,
                java.util.OptionalInt.of(1),
                Optional.empty(),
                java.util.OptionalInt.empty(),
                0,
                0,
                Optional.empty(),
                Optional.empty(),
                T0,
                T0);
    }

    @Test
    void t2AuthorTriggerFiresWhenQueuedAndPrereqsMerged() {
        Candidate cand = candidate("JDK-8000001", CandidateStatus.QUEUED);
        Candidate prereq = candidate("JDK-8000002", CandidateStatus.MERGED);
        List<CandidatePrerequisite> edges = List.of(new CandidatePrerequisite("JDK-8000001", "JDK-8000002", SHA_B));

        Optional<NewJob> job = T2AuthorTrigger.evaluate(
                "job-1",
                cand,
                edges,
                bugId -> bugId.equals("JDK-8000002") ? Optional.of(prereq) : Optional.empty(),
                1);

        assertThat(job).isPresent();
        assertThat(job.get().kind()).isEqualTo(JobKind.AUTHOR);
        assertThat(job.get().triggerFingerprint()).isEqualTo("JDK-800000110");
    }

    @Test
    void t2AuthorTriggerSuppressedWhenPrereqNotMerged() {
        Candidate cand = candidate("JDK-8000001", CandidateStatus.QUEUED);
        Candidate prereq = candidate("JDK-8000002", CandidateStatus.QUEUED);
        List<CandidatePrerequisite> edges = List.of(new CandidatePrerequisite("JDK-8000001", "JDK-8000002", SHA_B));

        Optional<NewJob> job = T2AuthorTrigger.evaluate(
                "job-1",
                cand,
                edges,
                bugId -> bugId.equals("JDK-8000002") ? Optional.of(prereq) : Optional.empty(),
                1);

        assertThat(job).isEmpty();
    }

    @Test
    void t4ReviewTriggerFiresOnNewHeadSha() {
        Candidate cand = candidate("JDK-8000001", CandidateStatus.PR_OPEN);

        Optional<NewJob> job = T4ReviewTrigger.evaluate(
                "job-2",
                cand,
                101,
                SHA_A,
                Optional.empty(),
                false);

        assertThat(job).isPresent();
        assertThat(job.get().kind()).isEqualTo(JobKind.REVIEW);
        assertThat(job.get().triggerFingerprint()).isEqualTo("101" + SHA_A);

        // If same headSha was already reviewed, no new review
        Optional<NewJob> sameReview = T4ReviewTrigger.evaluate(
                "job-3",
                cand,
                101,
                SHA_A,
                Optional.of(SHA_A),
                false);
        assertThat(sameReview).isEmpty();

        // If daemon sync commit, G1 carries over without re-review
        Optional<NewJob> syncReview = T4ReviewTrigger.evaluate(
                "job-4",
                cand,
                101,
                SHA_B,
                Optional.of(SHA_A),
                true);
        assertThat(syncReview).isEmpty();
    }

    @Test
    void t5FixReviewTriggerQueuesFixOrClosesCeiling() {
        Candidate cand = candidate("JDK-8000001", CandidateStatus.REVIEWING);

        T5FixReviewTrigger.Decision decision1 = T5FixReviewTrigger.evaluate(
                "job-5",
                cand,
                101,
                999L,
                Outcome.REQUEST_CHANGES,
                0,
                3);
        assertThat(decision1.action()).isEqualTo(T5FixReviewTrigger.Action.QUEUE_FIX);
        assertThat(decision1.job().get().attempt()).isEqualTo(1);

        // Ceiling reached (3 attempts)
        T5FixReviewTrigger.Decision decisionCeiling = T5FixReviewTrigger.evaluate(
                "job-6",
                cand,
                101,
                999L,
                Outcome.REQUEST_CHANGES,
                3,
                3);
        assertThat(decisionCeiling.action()).isEqualTo(T5FixReviewTrigger.Action.CLOSE_CEILING_REACHED);
    }

    @Test
    void t7MergeDriftTriggerHandlesCleanAndConflictMerge() {
        Candidate cand = candidate("JDK-8000001", CandidateStatus.REVIEWING);

        // Head contains baseSha -> nothing needed
        T7MergeDriftTrigger.Decision upToDate = T7MergeDriftTrigger.evaluate(
                "job-7",
                cand,
                101,
                SHA_B,
                true,
                true,
                0,
                3);
        assertThat(upToDate.action()).isEqualTo(T7MergeDriftTrigger.Action.NONE);

        // Clean merge -> update branch
        T7MergeDriftTrigger.Decision clean = T7MergeDriftTrigger.evaluate(
                "job-8",
                cand,
                101,
                SHA_B,
                false,
                true,
                0,
                3);
        assertThat(clean.action()).isEqualTo(T7MergeDriftTrigger.Action.UPDATE_BRANCH);

        // Conflict merge -> queue fix
        T7MergeDriftTrigger.Decision conflict = T7MergeDriftTrigger.evaluate(
                "job-9",
                cand,
                101,
                SHA_B,
                false,
                false,
                0,
                3);
        assertThat(conflict.action()).isEqualTo(T7MergeDriftTrigger.Action.QUEUE_FIX);
        assertThat(conflict.job().get().kind()).isEqualTo(JobKind.FIX);
    }

    @Test
    void t8CiFailureTriggerQueuesFixOrCloses() {
        Candidate cand = candidate("JDK-8000001", CandidateStatus.REVIEWING);
        CiRun failedRun = new CiRun(
                101,
                SHA_A,
                java.util.OptionalLong.of(12345L),
                Optional.of(SHA_B),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[]"),
                T0);

        T8CiFailureTrigger.Decision decision = T8CiFailureTrigger.evaluate(
                "job-10",
                cand,
                101,
                SHA_A,
                Optional.of(failedRun),
                0,
                3);
        assertThat(decision.action()).isEqualTo(T8CiFailureTrigger.Action.QUEUE_FIX);

        T8CiFailureTrigger.Decision ceiling = T8CiFailureTrigger.evaluate(
                "job-11",
                cand,
                101,
                SHA_A,
                Optional.of(failedRun),
                3,
                3);
        assertThat(ceiling.action()).isEqualTo(T8CiFailureTrigger.Action.CLOSE_CEILING_REACHED);
    }

    @Test
    void t8FixFingerprintChangesAfterACiRetrigger() {
        Candidate fresh = candidate("JDK-8000001", CandidateStatus.PR_OPEN);
        Candidate retriggered = new Candidate(
                fresh.bugId(),
                fresh.title(),
                fresh.upstreamCommit(),
                fresh.security(),
                fresh.triageVerdict(),
                fresh.triageReason(),
                fresh.status(),
                fresh.issueNumber(),
                fresh.branch(),
                fresh.prNumber(),
                1,
                fresh.prerequisiteEpoch(),
                fresh.failureReason(),
                fresh.mergeCommit(),
                fresh.createdAt(),
                fresh.updatedAt());
        CiRun failedRun = new CiRun(
                101,
                SHA_A,
                java.util.OptionalLong.of(12345L),
                Optional.of(SHA_B),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[]"),
                T0);

        NewJob first = T8CiFailureTrigger.evaluate("job-10", fresh, 101, SHA_A, Optional.of(failedRun), 0, 3)
                .job().orElseThrow();
        NewJob second = T8CiFailureTrigger.evaluate("job-11", retriggered, 101, SHA_A, Optional.of(failedRun), 1, 3)
                .job().orElseThrow();

        // No retrigger yet: the key is the unchanged "pr_number + head_sha", so rows queued before stay valid.
        assertThat(first.triggerFingerprint()).isEqualTo("101" + SHA_A);
        // After a re-run the same head and run fail again: the key differs, so the next fix is not a duplicate.
        assertThat(second.triggerFingerprint()).isEqualTo("101" + SHA_A + ":r1");
        assertThat(second.attempt()).isEqualTo(2);
    }

    @Test
    void t11ApproveTriggerEvaluatesReviewResult() {
        JobResult passResult = new JobResult(
                JobKind.REVIEW,
                "JDK-8000001",
                Outcome.APPROVE,
                Optional.empty(),
                List.of(),
                Optional.empty(),
                "Looks good",
                List.of(),
                Optional.empty(),
                Optional.of(new JobResult.Tests("pass", List.of("tier1"), Optional.empty())),
                List.of());
        assertThat(T11ApproveTrigger.evaluate(passResult)).isTrue();

        JobResult blockerResult = new JobResult(
                JobKind.REVIEW,
                "JDK-8000001",
                Outcome.APPROVE,
                Optional.empty(),
                List.of(),
                Optional.empty(),
                "Looks good",
                List.of(),
                Optional.empty(),
                Optional.of(new JobResult.Tests("pass", List.of("tier1"), Optional.empty())),
                List.of(new JobResult.Finding("blocker", "src/Foo.java", "NPE")));
        assertThat(T11ApproveTrigger.evaluate(blockerResult)).isFalse();
    }

    @Test
    void t12MergeTriggerEvaluatesGates() {
        T12MergeTrigger.GateEvaluation allPass = new T12MergeTrigger.GateEvaluation(true, true, true, true, true);
        assertThat(T12MergeTrigger.evaluate(allPass)).isTrue();

        T12MergeTrigger.GateEvaluation oneFail = new T12MergeTrigger.GateEvaluation(true, true, false, true, true);
        assertThat(T12MergeTrigger.evaluate(oneFail)).isFalse();
    }

    @Test
    void t14CiUnavailableTriggerRetriggersOrFails() {
        Instant now = T0.plus(Duration.ofMinutes(20));
        Duration startTimeout = Duration.ofMinutes(15);
        Duration ciTimeout = Duration.ofHours(3);

        // Missing run past start timeout, retriggers available (0 < 2)
        T14CiUnavailableTrigger.Action act1 = T14CiUnavailableTrigger.evaluate(
                101,
                SHA_A,
                T0,
                Optional.empty(),
                now,
                startTimeout,
                ciTimeout,
                0,
                2);
        assertThat(act1).isEqualTo(T14CiUnavailableTrigger.Action.RETRIGGER_CI);

        // Missing run past start timeout, no retriggers left (2 == 2)
        T14CiUnavailableTrigger.Action act2 = T14CiUnavailableTrigger.evaluate(
                101,
                SHA_A,
                T0,
                Optional.empty(),
                now,
                startTimeout,
                ciTimeout,
                2,
                2);
        assertThat(act2).isEqualTo(T14CiUnavailableTrigger.Action.FAIL_CI_UNAVAILABLE);
    }

    @Test
    void aCancelledOrTimedOutRunIsT14AndNotT8() {
        Candidate cand = candidate("JDK-8000001", CandidateStatus.REVIEWING);
        for (String conclusion : List.of("cancelled", "timed_out")) {
            CiRun run = new CiRun(
                    101, SHA_A, java.util.OptionalLong.of(12345L), Optional.of(SHA_B), Optional.of("completed"),
                    Optional.of(conclusion), Optional.of("[]"), T0);

            assertThat(T8CiFailureTrigger.evaluate("job-12", cand, 101, SHA_A, Optional.of(run), 0, 3).action())
                    .as("T8 on %s", conclusion).isEqualTo(T8CiFailureTrigger.Action.NONE);
            assertThat(T8CiFailureTrigger.evaluate("job-12", cand, 101, SHA_A, Optional.of(run), 3, 3).action())
                    .as("T8 at the ceiling on %s", conclusion).isEqualTo(T8CiFailureTrigger.Action.NONE);

            Instant now = T0.plus(Duration.ofMinutes(1));
            assertThat(T14CiUnavailableTrigger.evaluate(
                            101, SHA_A, T0, Optional.of(run), now, Duration.ofMinutes(15), Duration.ofHours(3), 0, 2))
                    .as("T14 on %s", conclusion).isEqualTo(T14CiUnavailableTrigger.Action.RETRIGGER_CI);
            assertThat(T14CiUnavailableTrigger.evaluate(
                            101, SHA_A, T0, Optional.of(run), now, Duration.ofMinutes(15), Duration.ofHours(3), 2, 2))
                    .as("T14 without retriggers on %s", conclusion)
                    .isEqualTo(T14CiUnavailableTrigger.Action.FAIL_CI_UNAVAILABLE);
        }
    }
}
