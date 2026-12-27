package jchaos.watch.triggers;

import java.util.Optional;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.result.Outcome;
import jchaos.store.Candidate;
import jchaos.store.NewJob;

/**
 * Trigger T5: Reviewer verdict REQUEST_CHANGES (architecture 5.2).
 */
public final class T5FixReviewTrigger {

    public enum Action {
        QUEUE_FIX,
        CLOSE_CEILING_REACHED,
        NONE
    }

    public record Decision(Action action, Optional<NewJob> job) {
        public static Decision queueFix(NewJob job) {
            return new Decision(Action.QUEUE_FIX, Optional.of(job));
        }

        public static Decision closeCeiling() {
            return new Decision(Action.CLOSE_CEILING_REACHED, Optional.empty());
        }

        public static Decision none() {
            return new Decision(Action.NONE, Optional.empty());
        }
    }

    private T5FixReviewTrigger() {}

    public static String fingerprint(int prNumber, long reviewId) {
        return prNumber + String.valueOf(reviewId);
    }

    /**
     * Evaluates action on review outcome.
     *
     * @param jobId          generated job id (ULID)
     * @param candidate      candidate
     * @param prNumber       PR number
     * @param reviewId       GitHub review id or review job id hash
     * @param reviewOutcome  the review outcome
     * @param fixCount       number of previous fix jobs for this candidate
     * @param maxFixAttempts maximum fix attempts allowed (limits.max-fix-attempts, default 3)
     * @return Decision on whether to queue a fix job or close
     */
    public static Decision evaluate(
            String jobId,
            Candidate candidate,
            int prNumber,
            long reviewId,
            Outcome reviewOutcome,
            int fixCount,
            int maxFixAttempts) {
        if (candidate.status() != CandidateStatus.REVIEWING && candidate.status() != CandidateStatus.PR_OPEN) {
            return Decision.none();
        }

        if (reviewOutcome != Outcome.REQUEST_CHANGES) {
            return Decision.none();
        }

        if (fixCount >= maxFixAttempts) {
            return Decision.closeCeiling();
        }

        int nextAttempt = fixCount + 1;
        String fp = fingerprint(prNumber, reviewId);
        NewJob fixJob = new NewJob(jobId, candidate.bugId(), JobKind.FIX, fp, nextAttempt);
        return Decision.queueFix(fixJob);
    }
}
