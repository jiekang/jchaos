package jchaos.pr;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import jchaos.config.JchaosConfig;
import jchaos.github.GitHubGateway;
import jchaos.github.OpContext;
import jchaos.github.PullSnapshot;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.Ulid;
import jchaos.store.Candidate;
import jchaos.store.CandidatePatch;
import jchaos.store.Durability;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.JobPatch;
import jchaos.store.NewEvent;
import jchaos.store.NewJob;
import jchaos.store.StateStore;
import jchaos.store.StateWriter;
import jchaos.watch.triggers.T4ReviewTrigger;
import org.jboss.logging.Logger;

/**
 * Janitor pass for cleaning up stuck or abandoned open PRs (architecture 8.4, WP4.5).
 */
@ApplicationScoped
public class Janitor {

    private static final Logger LOG = Logger.getLogger(Janitor.class);

    private final StateStore store;
    private final GitHubGateway gateway;
    private final JchaosConfig config;
    private final Clock clock;
    private final ResultProcessor resultProcessor;

    @Inject
    public Janitor(
            StateStore store,
            GitHubGateway gateway,
            JchaosConfig config,
            Clock clock,
            ResultProcessor resultProcessor) {
        this.store = store;
        this.gateway = gateway;
        this.config = config;
        this.clock = clock;
        this.resultProcessor = resultProcessor;
    }

    /**
     * Runs a janitor pass over all in-flight PRs.
     */
    public void runJanitorPass() {
        List<Candidate> openCandidates = store.candidatesByStatus(Set.of(
                CandidateStatus.PR_OPEN,
                CandidateStatus.REVIEWING,
                CandidateStatus.FIXING));

        for (Candidate candidate : openCandidates) {
            try {
                processCandidateJanitor(candidate);
            } catch (Exception e) {
                LOG.warn("janitor failed for candidate " + candidate.bugId(), e);
            }
        }
    }

    private void processCandidateJanitor(Candidate candidate) {
        if (candidate.prNumber().isEmpty() || candidate.branch().isEmpty()) {
            return;
        }

        int prNumber = candidate.prNumber().getAsInt();
        String branch = candidate.branch().get();

        Optional<PullSnapshot> prOpt = gateway.findPullByHead(branch);
        if (prOpt.isEmpty() || !prOpt.get().open()) {
            // PR was closed on GitHub
            store.run(Durability.NORMAL, writer -> {
                writer.updateCandidate(candidate.bugId(), Optional.empty(), CandidatePatch.status(CandidateStatus.CLOSED).setFailureReason("pr_closed_externally"));
                cancelActiveJobs(writer, candidate.bugId(), "pr_closed_externally");
            });
            resultProcessor.closeCandidateIssue(candidate.bugId(), CandidateStatus.CLOSED, "PR closed externally");
            return;
        }

        String currentHead = prOpt.get().headSha();

        // Check if there is an active job running for this candidate
        boolean hasActiveJob = false;
        for (JobKind kind : JobKind.values()) {
            if (store.activeJob(candidate.bugId(), kind).isPresent()) {
                hasActiveJob = true;
                break;
            }
        }

        if (hasActiveJob) {
            return;
        }

        // If in PR_OPEN state with no active job, ensure review is queued
        if (candidate.status() == CandidateStatus.PR_OPEN) {
            Optional<Job> latestReview = store.latestJob(candidate.bugId(), JobKind.REVIEW);
            Optional<String> reviewedSha = latestReview.flatMap(this::parseJobResult).flatMap(jchaos.result.JobResult::headSha);

            Optional<NewJob> reviewJob = T4ReviewTrigger.evaluate(
                    new Ulid(clock).next(),
                    candidate,
                    prNumber,
                    currentHead,
                    reviewedSha,
                    false);

            if (reviewJob.isPresent()) {
                store.run(Durability.NORMAL, writer -> {
                    writer.insertJob(reviewJob.get());
                    writer.updateCandidate(candidate.bugId(), Optional.of(CandidateStatus.PR_OPEN), CandidatePatch.status(CandidateStatus.REVIEWING));
                });
            }
        }
    }

    private Optional<jchaos.result.JobResult> parseJobResult(Job job) {
        if (job.resultJson().isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(jchaos.result.JobContract.parseResult(job.resultJson().get()));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private void cancelActiveJobs(StateWriter writer, String bugId, String reason) {
        Instant now = clock.instant();
        for (Job job : writer.jobsOf(bugId)) {
            if (job.state().isActive()) {
                JobPatch patch = JobPatch.to(JobState.CANCELLED)
                        .setFinishedAt(now)
                        .setFailureReason(reason)
                        .clearContainerId()
                        .clearLeaseUntil()
                        .clearNotBefore();
                if (writer.transitionJob(job.jobId(), job.state(), patch)) {
                    writer.appendEvent(NewEvent.of(EventTypes.JOB_CANCELLED)
                            .bug(bugId)
                            .job(job.jobId())
                            .with("kind", job.kind().wire())
                            .with("attempt", job.attempt())
                            .with("reason", reason));
                }
            }
        }
    }
}
