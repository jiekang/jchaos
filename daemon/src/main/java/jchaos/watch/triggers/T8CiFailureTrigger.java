package jchaos.watch.triggers;

import java.util.Optional;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.store.Candidate;
import jchaos.store.CiRun;
import jchaos.store.NewJob;

/**
 * Trigger T8: CI run for PR head completes with failed job (architecture 5.2).
 */
public final class T8CiFailureTrigger {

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

    private T8CiFailureTrigger() {}

    public static String fingerprint(int prNumber, String headSha) {
        return prNumber + headSha;
    }

    /**
     * The fingerprint of a {@code fix} job queued by T8. A re-run of the failed jobs keeps the head and the run id, so
     * once a retrigger has been made the retrigger count is part of the key: the next failure of the same head can
     * queue another {@code fix}, up to {@code limits.max-fix-attempts}. With no retrigger the key is
     * {@link #fingerprint(int, String)}.
     */
    public static String fingerprint(int prNumber, String headSha, int ciRetriggers) {
        return ciRetriggers == 0 ? fingerprint(prNumber, headSha) : fingerprint(prNumber, headSha) + ":r" + ciRetriggers;
    }

    /**
     * Evaluates CI run outcome for a PR head.
     *
     * @param jobId          generated job id (ULID)
     * @param candidate      candidate
     * @param prNumber       PR number
     * @param headSha        head SHA of PR
     * @param ciRun          observed CI run
     * @param fixCount       number of previous fix jobs
     * @param maxFixAttempts maximum fix attempts allowed
     * @return Decision
     */
    public static Decision evaluate(
            String jobId,
            Candidate candidate,
            int prNumber,
            String headSha,
            Optional<CiRun> ciRun,
            int fixCount,
            int maxFixAttempts) {
        return evaluate(jobId, candidate, prNumber, headSha, ciRun, fixCount, maxFixAttempts, false);
    }

    /**
     * Evaluates CI run outcome for a PR head, with T8 suppression while a ci-assess job for the head is active.
     */
    public static Decision evaluate(
            String jobId,
            Candidate candidate,
            int prNumber,
            String headSha,
            Optional<CiRun> ciRun,
            int fixCount,
            int maxFixAttempts,
            boolean assessActive) {
        if (candidate.status() != CandidateStatus.PR_OPEN &&
                candidate.status() != CandidateStatus.REVIEWING &&
                candidate.status() != CandidateStatus.FIXING) {
            return Decision.none();
        }

        if (ciRun.isEmpty()) {
            return Decision.none();
        }

        CiRun run = ciRun.get();
        if (!"completed".equalsIgnoreCase(run.status().orElse(""))) {
            return Decision.none();
        }

        String conclusion = run.conclusion().orElse("");
        if ("success".equalsIgnoreCase(conclusion)) {
            return Decision.none();
        }

        // A cancelled or timed-out run is an infrastructure fault that T14 handles, not a PR fault.
        if ("cancelled".equalsIgnoreCase(conclusion) || "timed_out".equalsIgnoreCase(conclusion)) {
            return Decision.none();
        }

        if (run.waiverJobId().isPresent()) {
            return Decision.none();
        }

        if (assessActive) {
            return Decision.none();
        }

        // CI run completed with failure (or another conclusion that is neither success, cancelled nor timed out).
        if (fixCount >= maxFixAttempts) {
            return Decision.closeCeiling();
        }

        int nextAttempt = fixCount + 1;
        String fp = fingerprint(prNumber, headSha, candidate.ciRetriggers());
        NewJob fixJob = new NewJob(jobId, candidate.bugId(), JobKind.FIX, fp, nextAttempt);
        return Decision.queueFix(fixJob);
    }
}
