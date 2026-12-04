package jchaos.watch.triggers;

import java.util.Optional;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.store.Candidate;
import jchaos.store.NewJob;

/**
 * Trigger T4: PR opened or updated by the daemon and not yet reviewed at its current head SHA (architecture 5.2).
 */
public final class T4ReviewTrigger {

    private T4ReviewTrigger() {}

    public static String fingerprint(int prNumber, String headSha) {
        return prNumber + headSha;
    }

    /**
     * Evaluates whether a review job should be created for this PR and head SHA.
     *
     * @param jobId              the generated job id (ULID)
     * @param candidate          the candidate
     * @param prNumber           the pull request number
     * @param headSha            current head SHA of the PR
     * @param reviewedHeadSha    the head SHA that was already reviewed and approved/reviewed, if any
     * @param isDaemonSyncCommit whether headSha is a daemon sync commit (carrying over G1)
     * @return NewJob if T4 condition holds, otherwise empty
     */
    public static Optional<NewJob> evaluate(
            String jobId,
            Candidate candidate,
            int prNumber,
            String headSha,
            Optional<String> reviewedHeadSha,
            boolean isDaemonSyncCommit) {
        if (candidate.status() != CandidateStatus.PR_OPEN && candidate.status() != CandidateStatus.REVIEWING) {
            return Optional.empty();
        }

        // If this head SHA has already been reviewed, no new review
        if (reviewedHeadSha.isPresent() && reviewedHeadSha.get().equals(headSha)) {
            return Optional.empty();
        }

        // If head SHA is a daemon sync commit (e.g. update-branch or empty retrigger), G1 carries over without re-review
        if (isDaemonSyncCommit && reviewedHeadSha.isPresent()) {
            return Optional.empty();
        }

        String fp = fingerprint(prNumber, headSha);
        return Optional.of(new NewJob(jobId, candidate.bugId(), JobKind.REVIEW, fp, 1));
    }
}
