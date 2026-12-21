package jchaos.watch;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import jchaos.config.JchaosConfig;
import jchaos.github.GitHubAuthException;
import jchaos.github.RateLimitedException;
import jchaos.model.CandidateStatus;
import jchaos.store.Candidate;
import jchaos.store.CiRun;
import jchaos.store.StateStore;
import org.jboss.logging.Logger;

/**
 * The watch cycle's part of the CI assessment evidence (architecture 8.3.1, 9): it writes the private copy when a CI
 * run has failed in a way that can be assessed, and deletes it when the PR is merged or closed. T15 itself, and the
 * {@code ci-assess} job it queues, are decided elsewhere (WP CA.4); this class only makes sure the evidence is there
 * before they are.
 */
@ApplicationScoped
public class CiEvidenceService {

    private static final Logger LOG = Logger.getLogger(CiEvidenceService.class);

    /** The candidate statuses that have an open PR. */
    private static final Set<CandidateStatus> OPEN_PR = EnumSet.of(
            CandidateStatus.PR_OPEN, CandidateStatus.REVIEWING, CandidateStatus.FIXING, CandidateStatus.MERGING);

    private final StateStore store;
    private final JchaosConfig config;
    private final CiEvidenceCollector collector;
    private final CiEvidenceStore evidence;

    @Inject
    public CiEvidenceService(StateStore store, JchaosConfig config, CiEvidenceCollector collector, CiEvidenceStore evidence) {
        this.store = store;
        this.config = config;
        this.collector = collector;
        this.evidence = evidence;
    }

    /**
     * Whether the run is one whose failure can be assessed: completed with {@code failure}, with at least one failed
     * job and every failed job a {@code test-*} job. This is the part of T15 that concerns the run (a failed
     * {@code build-*} job, a cancelled or timed-out run never is); G1, the budget and the head are T15's own.
     */
    public static boolean assessable(CiRun run) {
        List<String> failed = CiEvidenceCollector.failedJobs(run);
        return run.runId().isPresent()
                && "completed".equalsIgnoreCase(run.status().orElse(""))
                && "failure".equalsIgnoreCase(run.conclusion().orElse(""))
                && !failed.isEmpty()
                && failed.stream().allMatch(name -> name.startsWith("test-"));
    }

    /**
     * Makes sure the private evidence of an assessable run exists: collects it from GitHub and writes it, unless all
     * three files are there already. Does nothing when {@code ci.waiver.enabled} is false or the run is not
     * assessable. A GitHub or file error is logged and leaves nothing half-written for the launch to use, and the
     * next cycle tries again; a rate limit or an authentication failure is rethrown for the cycle to handle.
     *
     * @return whether the complete evidence exists afterwards
     */
    public boolean ensureEvidence(Candidate candidate, CiRun run) {
        if (!config.ci().waiver().enabled() || !assessable(run) || candidate.branch().isEmpty()) {
            return false;
        }
        long runId = run.runId().getAsLong();
        if (evidence.isComplete(run.prNumber(), run.headSha(), runId)) {
            return true;
        }
        try {
            CiEvidence collected = collector.collect(run, candidate.branch().get(), run.baseSha());
            evidence.write(run.prNumber(), run.headSha(), runId, collected);
            return true;
        } catch (RateLimitedException | GitHubAuthException e) {
            throw e;
        } catch (RuntimeException | IOException e) {
            LOG.warnf("CI evidence for PR #%d at %s not collected: %s", run.prNumber(), run.headSha(), e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Deletes the evidence of every PR that is no longer open (merged, closed or failed, or one that has no candidate).
     *
     * @return how many directories were deleted
     */
    public int cleanup() {
        int deleted = 0;
        for (CiEvidenceStore.Entry entry : evidence.entries()) {
            Optional<Candidate> candidate = store.candidateByPr(entry.prNumber());
            if (candidate.isPresent() && OPEN_PR.contains(candidate.get().status())) {
                continue;
            }
            try {
                evidence.delete(entry);
                deleted++;
            } catch (IOException | RuntimeException e) {
                LOG.warnf("CI evidence of PR #%d not deleted: %s", entry.prNumber(), e.getClass().getSimpleName());
            }
        }
        return deleted;
    }
}
