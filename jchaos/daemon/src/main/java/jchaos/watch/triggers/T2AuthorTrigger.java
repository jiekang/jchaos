package jchaos.watch.triggers;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.store.Candidate;
import jchaos.store.CandidatePrerequisite;
import jchaos.store.NewJob;

/**
 * Trigger T2: Candidate's triage verdict is ACCEPT, it has no branch or PR, and all prerequisites are MERGED (architecture 5.2).
 */
public final class T2AuthorTrigger {

    private T2AuthorTrigger() {}

    public static String fingerprint(String bugId, int attempt, int prerequisiteEpoch) {
        return bugId + attempt + prerequisiteEpoch;
    }

    /**
     * Evaluates whether an author job should be created.
     *
     * @param jobId           the generated job id (ULID)
     * @param candidate       the candidate
     * @param prerequisites   prerequisites of the candidate
     * @param candidateLookup lookup function for prerequisite candidates
     * @param attempt         the attempt number for author job
     * @return NewJob if T2 condition holds, otherwise empty
     */
    public static Optional<NewJob> evaluate(
            String jobId,
            Candidate candidate,
            List<CandidatePrerequisite> prerequisites,
            Function<String, Optional<Candidate>> candidateLookup,
            int attempt) {
        if (candidate.status() != CandidateStatus.QUEUED) {
            return Optional.empty();
        }
        if (candidate.branch().isPresent() || candidate.prNumber().isPresent()) {
            return Optional.empty();
        }

        // All prerequisites must be MERGED
        if (prerequisites != null && !prerequisites.isEmpty()) {
            boolean allMerged = prerequisites.stream().allMatch(p -> {
                Optional<Candidate> prereq = candidateLookup.apply(p.prerequisiteBugId());
                return prereq.isPresent() && prereq.get().status() == CandidateStatus.MERGED;
            });
            if (!allMerged) {
                return Optional.empty();
            }
        }

        String fp = fingerprint(candidate.bugId(), attempt, candidate.prerequisiteEpoch());
        return Optional.of(new NewJob(jobId, candidate.bugId(), JobKind.AUTHOR, fp, attempt));
    }
}
