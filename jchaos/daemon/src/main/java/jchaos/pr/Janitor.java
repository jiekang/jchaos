package jchaos.pr;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import jchaos.config.JchaosConfig;
import jchaos.github.GitHubGateway;
import jchaos.github.Markers;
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
import jchaos.store.InsertJobResult;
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
     * Runs a janitor pass over all in-flight PRs, then closes the open {@code backport/*} PRs that no candidate owns.
     * Serialised, because the watcher cycle and the daily scan both call it.
     */
    public synchronized void runJanitorPass() {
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

        try {
            closeOrphanBackportPulls();
        } catch (Exception e) {
            LOG.warn("janitor failed to close orphan backport PRs", e);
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
            // PR was closed on GitHub: leave the reason on it if it is there, then close the candidate
            if (prOpt.isPresent() && !prOpt.get().merged()) {
                gateway.closePull(OpContext.bug(candidate.bugId()), prNumber,
                        "jchaos: this PR was closed outside the daemon, so the backport of " + candidate.bugId()
                                + " is closed.");
            }
            closeCandidate(candidate, prNumber, "pr_closed_externally", "close_candidate");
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

        // No live job and no activity for policy.stale-pr-days: close the PR with the reason (8.4)
        int staleDays = config.policy().stalePrDays();
        if (staleDays > 0 && prOpt.get().updatedAt().isBefore(clock.instant().minus(Duration.ofDays(staleDays)))) {
            gateway.closePull(OpContext.bug(candidate.bugId()), prNumber,
                    "jchaos: closing this PR because it has had no activity for more than " + staleDays
                            + " days (policy.stale-pr-days) and no job is running for it.");
            closeCandidate(candidate, prNumber, "stale_pr", "close_stale");
            return;
        }

        if (candidate.status() == CandidateStatus.FIXING) {
            resumeFixing(candidate, prNumber);
            return;
        }

        if (candidate.status() == CandidateStatus.REVIEWING) {
            // A succeeded review is for the result processor and the merge gate; only a lost one is resumed here.
            boolean reviewSucceeded = store.latestJob(candidate.bugId(), JobKind.REVIEW)
                    .map(j -> j.state() == JobState.SUCCEEDED)
                    .orElse(false);
            if (reviewSucceeded) {
                return;
            }
        }

        // PR_OPEN, or REVIEWING whose review job was lost: ensure a review is queued
        if (candidate.status() == CandidateStatus.PR_OPEN || candidate.status() == CandidateStatus.REVIEWING) {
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
                    NewJob job = reviewJob.get();
                    if (writer.insertJob(job) == InsertJobResult.INSERTED) {
                        writer.appendEvent(NewEvent.of(EventTypes.JOB_QUEUED)
                                .bug(candidate.bugId())
                                .job(job.jobId())
                                .with("kind", JobKind.REVIEW.wire())
                                .with("attempt", job.attempt())
                                .with("reason", "janitor_review")
                                .with("head_sha", currentHead));
                        writer.appendEvent(janitorAction(candidate.bugId(), "queue_review", prNumber));
                    }
                    if (candidate.status() == CandidateStatus.PR_OPEN
                            && writer.updateCandidate(candidate.bugId(), Optional.of(CandidateStatus.PR_OPEN), CandidatePatch.status(CandidateStatus.REVIEWING))) {
                        writer.appendEvent(NewEvent.of(EventTypes.STATUS_CHANGED)
                                .bug(candidate.bugId())
                                .with("from", CandidateStatus.PR_OPEN.wire())
                                .with("to", CandidateStatus.REVIEWING.wire())
                                .with("reason", "janitor_review"));
                    }
                });
            }
        }
    }

    /**
     * A {@code FIXING} candidate with no live job whose latest fix job did not succeed lost its fix. It goes back to
     * {@code PR_OPEN}, so that the review, CI and fix triggers evaluate the PR again.
     */
    private void resumeFixing(Candidate candidate, int prNumber) {
        boolean fixSucceeded = store.latestJob(candidate.bugId(), JobKind.FIX)
                .map(j -> j.state() == JobState.SUCCEEDED)
                .orElse(false);
        if (fixSucceeded) {
            return; // the result processor completes it
        }
        store.run(Durability.NORMAL, writer -> {
            if (writer.updateCandidate(candidate.bugId(), Optional.of(CandidateStatus.FIXING), CandidatePatch.status(CandidateStatus.PR_OPEN))) {
                writer.appendEvent(NewEvent.of(EventTypes.STATUS_CHANGED)
                        .bug(candidate.bugId())
                        .with("from", CandidateStatus.FIXING.wire())
                        .with("to", CandidateStatus.PR_OPEN.wire())
                        .with("reason", "janitor_fix_lost"));
                writer.appendEvent(janitorAction(candidate.bugId(), "resume_fixing", prNumber));
            }
        });
    }

    /** Closes the candidate with {@code reason}, cancels its jobs and closes its issue. */
    private void closeCandidate(Candidate candidate, int prNumber, String reason, String action) {
        store.run(Durability.NORMAL, writer -> {
            if (writer.updateCandidate(candidate.bugId(), Optional.empty(), CandidatePatch.status(CandidateStatus.CLOSED).setFailureReason(reason))) {
                writer.appendEvent(NewEvent.of(EventTypes.STATUS_CHANGED)
                        .bug(candidate.bugId())
                        .with("from", candidate.status().wire())
                        .with("to", CandidateStatus.CLOSED.wire())
                        .with("reason", reason));
                writer.appendEvent(NewEvent.of(EventTypes.PR_CLOSED)
                        .bug(candidate.bugId())
                        .with("pr", prNumber)
                        .with("reason", reason));
                writer.appendEvent(janitorAction(candidate.bugId(), action, prNumber));
            }
            cancelActiveJobs(writer, candidate.bugId(), reason);
        });
        resultProcessor.closeCandidateIssue(candidate.bugId(), CandidateStatus.CLOSED, reason);
    }

    /** Closes every open {@code backport/*} PR that no live candidate owns, with a reason comment. */
    private void closeOrphanBackportPulls() {
        List<PullSnapshot> openPulls = gateway.openBackportPulls(Optional.empty()).value().orElse(List.of());
        if (openPulls.isEmpty()) {
            return;
        }
        Set<CandidateStatus> live = EnumSet.noneOf(CandidateStatus.class);
        for (CandidateStatus status : CandidateStatus.values()) {
            if (!status.isTerminal()) {
                live.add(status);
            }
        }
        List<Candidate> candidates = store.candidatesByStatus(live);

        for (PullSnapshot pull : openPulls) {
            if (!pull.open() || !pull.headRef().startsWith("backport/") || isTracked(pull, candidates)) {
                continue;
            }
            gateway.closePull(OpContext.none(), pull.number(),
                    "jchaos: closing this PR because no backport candidate tracks it any more.");
            store.run(Durability.NORMAL, writer -> {
                writer.appendEvent(NewEvent.of(EventTypes.JANITOR)
                        .with("action", "close_orphan_pr")
                        .with("pr", pull.number()));
            });
        }
    }

    private static boolean isTracked(PullSnapshot pull, List<Candidate> candidates) {
        Optional<String> markerBug = pull.marker()
                .filter(m -> m instanceof Markers.BackportMarker)
                .map(m -> ((Markers.BackportMarker) m).bugId());
        for (Candidate c : candidates) {
            if (c.prNumber().isPresent() && c.prNumber().getAsInt() == pull.number()) {
                return true;
            }
            if (c.branch().isPresent() && c.branch().get().equals(pull.headRef())) {
                return true;
            }
            if (markerBug.isPresent() && markerBug.get().equals(c.bugId())) {
                return true;
            }
        }
        return false;
    }

    private static NewEvent janitorAction(String bugId, String action, int prNumber) {
        return NewEvent.of(EventTypes.JANITOR).bug(bugId).with("action", action).with("pr", prNumber);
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
