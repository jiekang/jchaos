package jchaos.watch.triggers;

import java.util.Optional;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.store.Candidate;
import jchaos.store.NewJob;

/**
 * Trigger T7: Base drift on the PR at the head of the merge train (architecture 5.2).
 */
public final class T7MergeDriftTrigger {

    public enum Action {
        UPDATE_BRANCH,
        QUEUE_FIX,
        CLOSE_CEILING_REACHED,
        NONE
    }

    public record Decision(Action action, Optional<NewJob> job) {
        public static Decision updateBranch() {
            return new Decision(Action.UPDATE_BRANCH, Optional.empty());
        }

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

    private T7MergeDriftTrigger() {}

    public static String fingerprint(int prNumber, String baseSha) {
        return prNumber + baseSha;
    }

    /**
     * Evaluates action for a PR at the head of the merge train with base drift.
     *
     * @param jobId                generated job id (ULID)
     * @param candidate            the candidate
     * @param prNumber             the PR number
     * @param baseSha              current master tip SHA
     * @param headContainsBaseSha  whether PR head already contains master tip
     * @param cleanMerge           whether branch merges cleanly onto baseSha without conflicts
     * @param fixCount             number of fix jobs already recorded
     * @param maxFixAttempts       maximum fix attempts allowed
     * @return Decision
     */
    public static Decision evaluate(
            String jobId,
            Candidate candidate,
            int prNumber,
            String baseSha,
            boolean headContainsBaseSha,
            boolean cleanMerge,
            int fixCount,
            int maxFixAttempts) {
        if (headContainsBaseSha) {
            return Decision.none();
        }

        if (cleanMerge) {
            return Decision.updateBranch();
        }

        // Conflict merge requires fix job or closes if fix ceiling reached
        if (fixCount >= maxFixAttempts) {
            return Decision.closeCeiling();
        }

        int nextAttempt = fixCount + 1;
        String fp = fingerprint(prNumber, baseSha);
        NewJob fixJob = new NewJob(jobId, candidate.bugId(), JobKind.FIX, fp, nextAttempt);
        return Decision.queueFix(fixJob);
    }
}
