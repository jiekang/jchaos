package jchaos.watch.triggers;

import java.util.Optional;
import jchaos.model.CandidateStatus;
import jchaos.store.Candidate;
import jchaos.store.CiAssessJob;
import jchaos.store.CiRun;
import jchaos.store.NewJob;
import jchaos.watch.CiEvidenceService;

/**
 * Trigger T15: CI run for PR head completes with failed test jobs on an approved PR (architecture 5.2, 8.3.1).
 */
public final class T15CiAssessTrigger {

    public enum Action {
        QUEUE_ASSESS,
        NONE
    }

    public record Decision(Action action, Optional<CiAssessJob.Target> target, Optional<NewJob> job) {
        public static Decision queueAssess(CiAssessJob.Target target, NewJob job) {
            return new Decision(Action.QUEUE_ASSESS, Optional.of(target), Optional.of(job));
        }

        public static Decision none() {
            return new Decision(Action.NONE, Optional.empty(), Optional.empty());
        }
    }

    private T15CiAssessTrigger() {}

    public static String fingerprint(int prNumber, String headSha, long runId) {
        return prNumber + ":" + headSha + ":" + runId;
    }

    /**
     * Evaluates whether Trigger T15 fires for a candidate and its CI run.
     *
     * <p>T15 fires when all of the following hold:
     * <ul>
     *   <li>The candidate has an open PR ({@code PR_OPEN}, {@code REVIEWING}, {@code FIXING}).
     *   <li>The branch is not a release branch.
     *   <li>The CI run has completed with {@code failure} and is assessable (every failed job is a test job, see {@link jchaos.github.CiJobNames}).
     *   <li>G1 holds for the PR at this head SHA (the PR is {@code review:approved}).
     *   <li>CI waiver is enabled ({@code ci.waiver.enabled}).
     *   <li>Fewer than {@code maxAssessments} {@code ci-assess} jobs have run for the PR.
     * </ul>
     *
     * @param jobId          generated job id (ULID)
     * @param candidate      the candidate
     * @param prNumber       the PR number
     * @param headSha        head SHA of the PR
     * @param ciRun          observed CI run
     * @param g1Holds        whether G1 holds for this head SHA
     * @param waiverEnabled  whether ci.waiver.enabled is true
     * @param assessCount    number of ci-assess jobs already run for this PR
     * @param maxAssessments maximum allowed ci-assess jobs (limits.max-ci-assessments)
     * @return Decision
     */
    public static Decision evaluate(
            String jobId,
            Candidate candidate,
            int prNumber,
            String headSha,
            Optional<CiRun> ciRun,
            boolean g1Holds,
            boolean waiverEnabled,
            int assessCount,
            int maxAssessments) {
        if (candidate.status() != CandidateStatus.PR_OPEN
                && candidate.status() != CandidateStatus.REVIEWING
                && candidate.status() != CandidateStatus.FIXING) {
            return Decision.none();
        }

        if (candidate.branch().isEmpty() || isReleaseBranch(candidate.branch().get())) {
            return Decision.none();
        }

        if (!waiverEnabled) {
            return Decision.none();
        }

        if (!g1Holds) {
            return Decision.none();
        }

        if (assessCount >= maxAssessments) {
            return Decision.none();
        }

        if (ciRun.isEmpty()) {
            return Decision.none();
        }

        CiRun run = ciRun.get();
        if (run.waiverJobId().isPresent()) {
            return Decision.none();
        }

        if (!CiEvidenceService.assessable(run)) {
            return Decision.none();
        }

        long runId = run.runId().getAsLong();
        CiAssessJob.Target target = new CiAssessJob.Target(prNumber, headSha, runId);
        NewJob job = CiAssessJob.newJob(jobId, candidate.bugId(), target);
        return Decision.queueAssess(target, job);
    }

    private static boolean isReleaseBranch(String branch) {
        return branch.startsWith("release/") || branch.startsWith("release-prep/");
    }
}
