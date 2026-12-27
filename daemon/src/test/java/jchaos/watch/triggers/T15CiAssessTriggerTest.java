package jchaos.watch.triggers;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.TriageVerdict;
import jchaos.store.Candidate;
import jchaos.store.CiAssessJob;
import jchaos.store.CiRun;
import org.junit.jupiter.api.Test;

/**
 * Trigger T15 unit tests: conditions for queueing ci-assess jobs, T8 suppression, and waiver interaction (architecture 5.2, 8.3.1).
 */
class T15CiAssessTriggerTest {

    private static final String SHA_A = "a".repeat(40);
    private static final String SHA_B = "b".repeat(40);
    private static final Instant T0 = Instant.parse("2026-12-17T12:00:00Z");

    private Candidate candidate(String bugId, CandidateStatus status, String branch) {
        return new Candidate(
                bugId,
                "Title " + bugId,
                SHA_A,
                false,
                Optional.of(TriageVerdict.ACCEPT),
                Optional.of("reason"),
                status,
                OptionalInt.of(101),
                Optional.of(branch),
                OptionalInt.empty(),
                0,
                0,
                Optional.empty(),
                Optional.empty(),
                T0,
                T0);
    }

    private CiRun testFailureRun(long runId, String headSha, String failedJobsJson) {
        return new CiRun(
                101,
                headSha,
                OptionalLong.of(runId),
                Optional.of(SHA_B),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of(failedJobsJson),
                T0);
    }

    @Test
    void t15FiresWhenAllConditionsMet() {
        Candidate cand = candidate("JDK-8000001", CandidateStatus.REVIEWING, "backport/JDK-8000001-fix");
        CiRun run = testFailureRun(12345L, SHA_A, "[\"test-linux-x64\", \"test-windows-x64\"]");

        T15CiAssessTrigger.Decision decision = T15CiAssessTrigger.evaluate(
                "job-1",
                cand,
                101,
                SHA_A,
                Optional.of(run),
                true,  // g1Holds
                true,  // waiverEnabled
                0,     // assessCount
                3      // maxAssessments
        );

        assertThat(decision.action()).isEqualTo(T15CiAssessTrigger.Action.QUEUE_ASSESS);
        assertThat(decision.target()).isPresent();
        CiAssessJob.Target target = decision.target().get();
        assertThat(target.prNumber()).isEqualTo(101);
        assertThat(target.headSha()).isEqualTo(SHA_A);
        assertThat(target.runId()).isEqualTo(12345L);
        assertThat(target.fingerprint()).isEqualTo("101:" + SHA_A + ":12345");

        assertThat(decision.job()).isPresent();
        assertThat(decision.job().get().kind()).isEqualTo(JobKind.CI_ASSESS);
        assertThat(decision.job().get().triggerFingerprint()).isEqualTo("101:" + SHA_A + ":12345");
        assertThat(decision.job().get().attempt()).isEqualTo(1);
    }

    @Test
    void t15SuppressedWhenWaiverDisabled() {
        Candidate cand = candidate("JDK-8000001", CandidateStatus.REVIEWING, "backport/JDK-8000001-fix");
        CiRun run = testFailureRun(12345L, SHA_A, "[\"test-linux-x64\"]");

        T15CiAssessTrigger.Decision decision = T15CiAssessTrigger.evaluate(
                "job-1", cand, 101, SHA_A, Optional.of(run),
                true,   // g1Holds
                false,  // waiverEnabled = false
                0, 3);

        assertThat(decision.action()).isEqualTo(T15CiAssessTrigger.Action.NONE);
        assertThat(decision.job()).isEmpty();
    }

    @Test
    void t15SuppressedWhenUnapprovedPr() {
        Candidate cand = candidate("JDK-8000001", CandidateStatus.REVIEWING, "backport/JDK-8000001-fix");
        CiRun run = testFailureRun(12345L, SHA_A, "[\"test-linux-x64\"]");

        T15CiAssessTrigger.Decision decision = T15CiAssessTrigger.evaluate(
                "job-1", cand, 101, SHA_A, Optional.of(run),
                false,  // g1Holds = false (unapproved PR)
                true,
                0, 3);

        assertThat(decision.action()).isEqualTo(T15CiAssessTrigger.Action.NONE);
    }

    @Test
    void t15SuppressedOnBuildFailure() {
        Candidate cand = candidate("JDK-8000001", CandidateStatus.REVIEWING, "backport/JDK-8000001-fix");
        // Mixed build and test failure
        CiRun runMixed = testFailureRun(12345L, SHA_A, "[\"build-linux-x64\", \"test-linux-x64\"]");
        T15CiAssessTrigger.Decision decisionMixed = T15CiAssessTrigger.evaluate(
                "job-1", cand, 101, SHA_A, Optional.of(runMixed),
                true, true, 0, 3);
        assertThat(decisionMixed.action()).isEqualTo(T15CiAssessTrigger.Action.NONE);

        // Build failure only
        CiRun runBuildOnly = testFailureRun(12345L, SHA_A, "[\"build-linux-x64\"]");
        T15CiAssessTrigger.Decision decisionBuildOnly = T15CiAssessTrigger.evaluate(
                "job-2", cand, 101, SHA_A, Optional.of(runBuildOnly),
                true, true, 0, 3);
        assertThat(decisionBuildOnly.action()).isEqualTo(T15CiAssessTrigger.Action.NONE);
    }

    @Test
    void t15SuppressedWhenRunCancelledOrTimedOut() {
        Candidate cand = candidate("JDK-8000001", CandidateStatus.REVIEWING, "backport/JDK-8000001-fix");
        CiRun cancelledRun = new CiRun(
                101, SHA_A, OptionalLong.of(12345L), Optional.of(SHA_B),
                Optional.of("completed"), Optional.of("cancelled"), Optional.of("[\"test-linux-x64\"]"), T0);

        T15CiAssessTrigger.Decision decision = T15CiAssessTrigger.evaluate(
                "job-1", cand, 101, SHA_A, Optional.of(cancelledRun),
                true, true, 0, 3);
        assertThat(decision.action()).isEqualTo(T15CiAssessTrigger.Action.NONE);

        CiRun timedOutRun = new CiRun(
                101, SHA_A, OptionalLong.of(12345L), Optional.of(SHA_B),
                Optional.of("completed"), Optional.of("timed_out"), Optional.of("[\"test-linux-x64\"]"), T0);
        T15CiAssessTrigger.Decision decisionTimedOut = T15CiAssessTrigger.evaluate(
                "job-2", cand, 101, SHA_A, Optional.of(timedOutRun),
                true, true, 0, 3);
        assertThat(decisionTimedOut.action()).isEqualTo(T15CiAssessTrigger.Action.NONE);
    }

    @Test
    void t15SuppressedWhenRunNotCompletedOrSucceeded() {
        Candidate cand = candidate("JDK-8000001", CandidateStatus.REVIEWING, "backport/JDK-8000001-fix");
        CiRun inProgressRun = new CiRun(
                101, SHA_A, OptionalLong.of(12345L), Optional.of(SHA_B),
                Optional.of("in_progress"), Optional.empty(), Optional.of("[\"test-linux-x64\"]"), T0);

        T15CiAssessTrigger.Decision decisionProgress = T15CiAssessTrigger.evaluate(
                "job-1", cand, 101, SHA_A, Optional.of(inProgressRun),
                true, true, 0, 3);
        assertThat(decisionProgress.action()).isEqualTo(T15CiAssessTrigger.Action.NONE);

        CiRun successRun = new CiRun(
                101, SHA_A, OptionalLong.of(12345L), Optional.of(SHA_B),
                Optional.of("completed"), Optional.of("success"), Optional.of("[]"), T0);
        T15CiAssessTrigger.Decision decisionSuccess = T15CiAssessTrigger.evaluate(
                "job-2", cand, 101, SHA_A, Optional.of(successRun),
                true, true, 0, 3);
        assertThat(decisionSuccess.action()).isEqualTo(T15CiAssessTrigger.Action.NONE);
    }

    @Test
    void t15SuppressedWhenMaxAssessmentsReached() {
        Candidate cand = candidate("JDK-8000001", CandidateStatus.REVIEWING, "backport/JDK-8000001-fix");
        CiRun run = testFailureRun(12345L, SHA_A, "[\"test-linux-x64\"]");

        T15CiAssessTrigger.Decision decision = T15CiAssessTrigger.evaluate(
                "job-1", cand, 101, SHA_A, Optional.of(run),
                true, true,
                3,  // assessCount == maxAssessments
                3   // maxAssessments
        );
        assertThat(decision.action()).isEqualTo(T15CiAssessTrigger.Action.NONE);
    }

    @Test
    void t15SuppressedOnReleaseBranch() {
        Candidate cand = candidate("JDK-8000001", CandidateStatus.REVIEWING, "release/11.0.34");
        CiRun run = testFailureRun(12345L, SHA_A, "[\"test-linux-x64\"]");

        T15CiAssessTrigger.Decision decision = T15CiAssessTrigger.evaluate(
                "job-1", cand, 101, SHA_A, Optional.of(run),
                true, true, 0, 3);
        assertThat(decision.action()).isEqualTo(T15CiAssessTrigger.Action.NONE);

        Candidate prepCand = candidate("JDK-8000001", CandidateStatus.REVIEWING, "release-prep/11.0.34");
        T15CiAssessTrigger.Decision decisionPrep = T15CiAssessTrigger.evaluate(
                "job-2", prepCand, 101, SHA_A, Optional.of(run),
                true, true, 0, 3);
        assertThat(decisionPrep.action()).isEqualTo(T15CiAssessTrigger.Action.NONE);
    }

    @Test
    void t15SuppressedWhenCandidateNotOpenPr() {
        CiRun run = testFailureRun(12345L, SHA_A, "[\"test-linux-x64\"]");

        for (CandidateStatus status : new CandidateStatus[]{
                CandidateStatus.DISCOVERED, CandidateStatus.STAGED, CandidateStatus.QUEUED,
                CandidateStatus.AUTHORING, CandidateStatus.MERGING, CandidateStatus.MERGED,
                CandidateStatus.CLOSED, CandidateStatus.FAILED, CandidateStatus.EXCLUDED,
                CandidateStatus.BLOCKED
        }) {
            Candidate cand = candidate("JDK-8000001", status, "backport/JDK-8000001-fix");
            T15CiAssessTrigger.Decision decision = T15CiAssessTrigger.evaluate(
                    "job-1", cand, 101, SHA_A, Optional.of(run),
                    true, true, 0, 3);
            if (status != CandidateStatus.PR_OPEN && status != CandidateStatus.REVIEWING && status != CandidateStatus.FIXING) {
                assertThat(decision.action()).as("status %s should be NONE", status).isEqualTo(T15CiAssessTrigger.Action.NONE);
            }
        }
    }

    @Test
    void t15SuppressedWhenWaiverAlreadyGranted() {
        Candidate cand = candidate("JDK-8000001", CandidateStatus.REVIEWING, "backport/JDK-8000001-fix");
        CiRun run = new CiRun(
                101, SHA_A, OptionalLong.of(12345L), Optional.of(SHA_B),
                Optional.of("completed"), Optional.of("failure"), Optional.of("[\"test-linux-x64\"]"), T0,
                Optional.of("waiver-job-1"), Optional.of("[\"test-linux-x64\"]"));

        T15CiAssessTrigger.Decision decision = T15CiAssessTrigger.evaluate(
                "job-1", cand, 101, SHA_A, Optional.of(run),
                true, true, 0, 3);
        assertThat(decision.action()).isEqualTo(T15CiAssessTrigger.Action.NONE);
    }

    @Test
    void t15NewHeadShaGeneratesNewFingerprint() {
        Candidate cand = candidate("JDK-8000001", CandidateStatus.REVIEWING, "backport/JDK-8000001-fix");
        CiRun run = testFailureRun(12346L, SHA_B, "[\"test-linux-x64\"]");

        T15CiAssessTrigger.Decision decision = T15CiAssessTrigger.evaluate(
                "job-2", cand, 101, SHA_B, Optional.of(run),
                true, true, 1, 3);

        assertThat(decision.action()).isEqualTo(T15CiAssessTrigger.Action.QUEUE_ASSESS);
        assertThat(decision.target().orElseThrow().fingerprint()).isEqualTo("101:" + SHA_B + ":12346");
    }

    // ---- T8 interaction

    @Test
    void t8SuppressionWhileCiAssessIsActive() {
        Candidate cand = candidate("JDK-8000001", CandidateStatus.REVIEWING, "backport/JDK-8000001-fix");
        CiRun run = testFailureRun(12345L, SHA_A, "[\"test-linux-x64\"]");

        // When ci-assess is active, T8 returns NONE
        T8CiFailureTrigger.Decision suppressed = T8CiFailureTrigger.evaluate(
                "fix-1", cand, 101, SHA_A, Optional.of(run), 0, 3, true);
        assertThat(suppressed.action()).isEqualTo(T8CiFailureTrigger.Action.NONE);

        // When ci-assess is NOT active and no waiver, T8 fires QUEUE_FIX
        T8CiFailureTrigger.Decision fires = T8CiFailureTrigger.evaluate(
                "fix-1", cand, 101, SHA_A, Optional.of(run), 0, 3, false);
        assertThat(fires.action()).isEqualTo(T8CiFailureTrigger.Action.QUEUE_FIX);
    }

    @Test
    void t8SuppressionWhenWaiverGranted() {
        Candidate cand = candidate("JDK-8000001", CandidateStatus.REVIEWING, "backport/JDK-8000001-fix");
        CiRun waivedRun = new CiRun(
                101, SHA_A, OptionalLong.of(12345L), Optional.of(SHA_B),
                Optional.of("completed"), Optional.of("failure"), Optional.of("[\"test-linux-x64\"]"), T0,
                Optional.of("waiver-job-1"), Optional.of("[\"test-linux-x64\"]"));

        T8CiFailureTrigger.Decision decision = T8CiFailureTrigger.evaluate(
                "fix-1", cand, 101, SHA_A, Optional.of(waivedRun), 0, 3, false);
        assertThat(decision.action()).isEqualTo(T8CiFailureTrigger.Action.NONE);
    }
}
