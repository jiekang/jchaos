package jchaos.pr;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import jchaos.config.JchaosConfig;
import jchaos.gate.CiRerun;
import jchaos.gate.MergeGate;
import jchaos.git.IntakeRepository;
import jchaos.git.MirrorManager;
import jchaos.github.Created;
import jchaos.github.GitHubGateway;
import jchaos.github.IssueUpdate;
import jchaos.github.Labels;
import jchaos.github.Markers;
import jchaos.publish.LabelMirror;
import jchaos.github.OpContext;
import jchaos.github.PullSnapshot;
import jchaos.github.PushResult;
import jchaos.github.ReviewEvent;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.Ulid;
import jchaos.publish.Templates;
import jchaos.result.JobContract;
import jchaos.result.JobResult;
import jchaos.result.Outcome;
import jchaos.store.Candidate;
import jchaos.store.CandidatePatch;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.InsertJobResult;
import jchaos.store.Job;
import jchaos.store.JobPatch;
import jchaos.store.NewEvent;
import jchaos.store.NewJob;
import jchaos.store.StateStore;
import jchaos.store.StateWriter;
import jchaos.watch.prereq.PrerequisiteResolution;
import jchaos.watch.prereq.PrerequisiteService;
import jchaos.watch.triggers.T4ReviewTrigger;
import jchaos.watch.triggers.T5FixReviewTrigger;
import org.jboss.logging.Logger;

/**
 * Handles outcomes of author, review, and fix jobs, PR creation, push verification,
 * review posting, and terminal issue closure (architecture 8.2, 8.4).
 */
@ApplicationScoped
public class ResultProcessor {

    private static final Logger LOG = Logger.getLogger(ResultProcessor.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** The {@code reason} of the {@code job_queued} event of a result that was abandoned for its remote branch. */
    private static final String STALE_REMOTE_BRANCH = "stale_remote_branch";
    private static final int EVENT_SCAN = 500;

    private final StateStore store;
    private final GitHubGateway gateway;
    private final MirrorManager mirror;
    private final IntakeRepository intake;
    private final PrerequisiteService prereqService;
    private final JchaosConfig config;
    private final Clock clock;
    private final MergeGate mergeGate;

    @Inject
    public ResultProcessor(
            StateStore store,
            GitHubGateway gateway,
            MirrorManager mirror,
            IntakeRepository intake,
            PrerequisiteService prereqService,
            JchaosConfig config,
            Clock clock,
            MergeGate mergeGate) {
        this.store = store;
        this.gateway = gateway;
        this.mirror = mirror;
        this.intake = intake;
        this.prereqService = prereqService;
        this.config = config;
        this.clock = clock;
        this.mergeGate = mergeGate;
    }

    public ResultProcessor(
            StateStore store,
            GitHubGateway gateway,
            MirrorManager mirror,
            IntakeRepository intake,
            PrerequisiteService prereqService,
            JchaosConfig config,
            Clock clock) {
        this(store, gateway, mirror, intake, prereqService, config, clock, null);
    }

    /**
     * Processes completed jobs that have not had their results handled yet.
     */
    public void processCompletedJobs() {
        List<Candidate> candidates = store.candidatesByStatus(Set.of(
                CandidateStatus.AUTHORING,
                CandidateStatus.REVIEWING,
                CandidateStatus.FIXING,
                CandidateStatus.PR_OPEN));
        LOG.debugf("results: checking the job results of %d candidate(s)", candidates.size());

        for (Candidate candidate : candidates) {
            processCandidate(candidate);
        }
    }

    /**
     * Processes the result of the newest finished job of one {@code AUTHORING}, {@code REVIEWING}, {@code FIXING}
     * or {@code PR_OPEN} candidate. Every side effect is idempotent, so the recovery pass (architecture 3.4.4) calls
     * this to complete a step that a crash interrupted.
     */
    public void processCandidate(Candidate candidate) {
        LOG.debugf("results: checking the finished jobs of %s (%s)", candidate.bugId(), candidate.status().wire());
        if (candidate.status() == CandidateStatus.AUTHORING) {
            store.latestJob(candidate.bugId(), JobKind.AUTHOR)
                    .filter(j -> j.state() == JobState.SUCCEEDED)
                    .ifPresent(j -> processAuthorResult(candidate, j));
        } else if (candidate.status() == CandidateStatus.REVIEWING) {
            store.latestJob(candidate.bugId(), JobKind.REVIEW)
                    .filter(j -> j.state() == JobState.SUCCEEDED)
                    .ifPresent(j -> processReviewResult(candidate, j));
        } else if (candidate.status() == CandidateStatus.FIXING) {
            store.latestJob(candidate.bugId(), JobKind.FIX)
                    .filter(j -> j.state() == JobState.SUCCEEDED)
                    .ifPresent(j -> processFixResult(candidate, j));
        }
        if (mergeGate != null) {
            store.latestJob(candidate.bugId(), JobKind.CI_ASSESS)
                    .filter(j -> j.state() == JobState.SUCCEEDED)
                    .ifPresent(mergeGate::processCiWaiver);
        }
    }

    /**
     * The branch of a candidate: {@code backport/<bug>-<slug>}, with a suffix {@code -r<n>} after {@code n} author
     * results were abandoned because the remote branch of that name held other commits (3.4.4).
     */
    public String branchFor(Candidate candidate) {
        String branch = "backport/" + candidate.bugId() + "-" + sanitizeSlug(candidate.title());
        int stale = 0;
        for (Event event : store.eventsOf(candidate.bugId(), EVENT_SCAN)) {
            if (EventTypes.JOB_QUEUED.equals(event.type())
                    && STALE_REMOTE_BRANCH.equals(detail(event).path("reason").asText())) {
                stale++;
            }
        }
        return stale == 0 ? branch : branch + "-r" + stale;
    }

    /**
     * Returns the author or fix result of the job to the queue because the branch it must push to holds other commits:
     * the remote branch is never overwritten (3.4.4). No attempt is consumed.
     */
    private void requeueForStaleBranch(Job job, String branch) {
        LOG.warnf("remote branch %s differs from the result of job %s: the job runs again", branch, job.jobId());
        store.run(Durability.FULL, writer -> {
            if (writer.transitionJob(
                    job.jobId(),
                    JobState.SUCCEEDED,
                    JobPatch.to(JobState.QUEUED)
                            .clearContainerId()
                            .clearLeaseUntil()
                            .clearWorktreePath()
                            .clearFinishedAt()
                            .clearResultJson())) {
                writer.appendEvent(NewEvent.of(EventTypes.JOB_QUEUED)
                        .bug(job.bugId())
                        .job(job.jobId())
                        .with("kind", job.kind().wire())
                        .with("attempt", job.attempt())
                        .with("reason", STALE_REMOTE_BRANCH)
                        .with("branch", branch));
            }
        });
    }

    private static JsonNode detail(Event event) {
        try {
            return JSON.readTree(event.detailJson().orElse("{}"));
        } catch (JsonProcessingException e) {
            return JSON.createObjectNode();
        }
    }

    /**
     * The commit that the interrupted {@code push_branch} of a job named: the {@code intent} event has the target
     * {@code <branch>:<sha>} (the guard of 3.4.4 against pushing a second retrigger commit).
     */
    private Optional<String> recordedPushOf(String bugId, String jobId) {
        for (Event event : store.eventsOf(bugId, EVENT_SCAN)) {
            if (EventTypes.INTENT.equals(event.type()) && event.jobId().filter(jobId::equals).isPresent()) {
                JsonNode detail = detail(event);
                String target = detail.path("target").asText();
                if ("push_branch".equals(detail.path("action").asText()) && target.contains(":")) {
                    return Optional.of(target.substring(target.lastIndexOf(':') + 1));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Records the merge of a candidate's PR (a squash commit on the base branch): the {@code merged} status with the
     * merge commit, the dependents promoted, the issue closed and the branch deleted. Each part is idempotent.
     */
    public void recordMerged(Candidate candidate, String mergeCommitSha) {
        store.run(Durability.NORMAL, writer -> {
            CandidatePatch patch = CandidatePatch.status(CandidateStatus.MERGED).setMergeCommit(mergeCommitSha);
            writer.updateCandidate(candidate.bugId(), Optional.empty(), patch);
            cancelActiveJobs(writer, candidate.bugId(), "merged");
            writer.appendEvent(new NewEvent(
                    EventTypes.STATUS_CHANGED,
                    Optional.of(candidate.bugId()),
                    Optional.empty(),
                    Map.of("to", CandidateStatus.MERGED.wire(), "merge_commit", mergeCommitSha)));
            if (candidate.status() != CandidateStatus.MERGED) {
                // The documented pr_merged event (data-formats 14.1): the daily report counts merges and finds the
                // waiver of a merged PR from it.
                NewEvent merged = NewEvent.of(EventTypes.PR_MERGED)
                        .bug(candidate.bugId())
                        .with("merge_commit", mergeCommitSha);
                writer.appendEvent(candidate.prNumber().isPresent() ? merged.with("pr_number", candidate.prNumber().getAsInt()) : merged);
            }
            prereqService.promoteDependentsOnMerge(writer, candidate.bugId());
        });
        finishMerged(candidate);
    }

    /**
     * What follows the {@code merged} status: the issue closed with its {@code status:merged} label and the branch
     * deleted. Idempotent, and the recovery pass repeats it for a merge that the daemon was killed in the middle of.
     */
    public void finishMerged(Candidate candidate) {
        closeCandidateIssue(candidate.bugId(), CandidateStatus.MERGED, "Merged");
        candidate.branch().ifPresent(branch -> gateway.deleteBranch(OpContext.bug(candidate.bugId()), branch));
    }

    // ---- AUTHOR Result Processing

    private void processAuthorResult(Candidate candidate, Job job) {
        Optional<JobResult> resultOpt = parseJobResult(job);
        if (resultOpt.isEmpty()) {
            failCandidate(candidate, "missing_job_result");
            return;
        }
        JobResult result = resultOpt.get();
        OpContext ctx = OpContext.job(candidate.bugId(), job.jobId());

        if (result.outcome() == Outcome.READY) {
            String headSha = result.headSha().orElse("");
            if (headSha.isBlank()) {
                failCandidate(candidate, "ready_without_head_sha");
                return;
            }

            // Path & security check: ensure no .github/ files modified
            if (mirror.exists(headSha)) {
                List<String> changed = mirror.changedPaths(mirror.originBase(), headSha);
                if (changed.stream().anyMatch(p -> p.startsWith(".github/"))) {
                    failCandidate(candidate, "modified_github_workflows");
                    return;
                }
            }

            String branch = branchFor(candidate);

            // Push branch to origin: a remote branch with other commits is never overwritten (3.4.4)
            if (gateway.pushBranch(ctx, branch, headSha, false) == PushResult.REMOTE_DIFFERS) {
                requeueForStaleBranch(job, branch);
                return;
            }

            // Open PR
            Markers.BackportMarker marker = new Markers.BackportMarker(candidate.bugId(), candidate.upstreamCommit());
            String title = Templates.backportPrTitle(candidate.bugId(), candidate.title());
            String body = Templates.prBody(candidate, result, marker);

            Created<PullSnapshot> pr = gateway.ensurePull(ctx, marker, branch, title, body);
            int prNumber = pr.value().number();

            // Link PR to candidate
            store.run(Durability.NORMAL, writer -> {
                CandidatePatch patch = CandidatePatch.create()
                        .setBranch(branch)
                        .setPrNumber(prNumber)
                        .setStatus(CandidateStatus.PR_OPEN);
                boolean linked = writer.updateCandidate(candidate.bugId(), Optional.of(CandidateStatus.AUTHORING), patch);
                if (linked) {
                    writer.appendEvent(branchPushed(candidate.bugId(), job.jobId(), branch, prNumber, headSha));
                    writer.appendEvent(NewEvent.of(EventTypes.PR_OPENED)
                            .bug(candidate.bugId())
                            .job(job.jobId())
                            .with("branch", branch)
                            .with("pr", prNumber)
                            .with("head_sha", headSha));
                }
                writer.appendEvent(new NewEvent(
                        EventTypes.STATUS_CHANGED,
                        Optional.of(candidate.bugId()),
                        Optional.of(job.jobId()),
                        Map.of("from", CandidateStatus.AUTHORING.wire(),
                               "to", CandidateStatus.PR_OPEN.wire(),
                               "pr_number", String.valueOf(prNumber),
                               "branch", branch)
                ));
            });

            // Queue initial review (T4)
            queueReviewIfEligible(candidate.bugId(), prNumber, headSha);

        } else if (result.outcome() == Outcome.CANNOT_BACKPORT) {
            handleCannotBackport(candidate, job, result, Optional.empty());
        } else {
            failCandidate(candidate, "author_failed: " + result.summary());
        }
    }

    // ---- REVIEW Result Processing

    private void processReviewResult(Candidate candidate, Job job) {
        Optional<JobResult> resultOpt = parseJobResult(job);
        if (resultOpt.isEmpty()) {
            return;
        }
        JobResult result = resultOpt.get();
        if (candidate.prNumber().isEmpty()) {
            return;
        }
        int prNumber = candidate.prNumber().getAsInt();
        String headSha = result.headSha().orElse("");
        OpContext ctx = OpContext.job(candidate.bugId(), job.jobId());

        // Post review comments on PR (the gateway does not post a second review of the same head) and record it
        String reviewBody = Templates.reviewBody(result);
        gateway.postReview(ctx, prNumber, headSha, ReviewEvent.COMMENT, reviewBody);
        recordReviewPosted(candidate.bugId(), job.jobId(), prNumber, headSha);

        if (result.outcome() == Outcome.APPROVE) {
            boolean cleanFindings = result.findings().stream()
                    .noneMatch(f -> "blocker".equalsIgnoreCase(f.severity()) || "major".equalsIgnoreCase(f.severity()));
            // The verdict only counts for the head it reviewed: a newer head has not been approved
            boolean reviewedHeadIsCurrent = !headSha.isBlank()
                    && gateway.pull(prNumber).filter(p -> headSha.equals(p.headSha())).isPresent();
            if (cleanFindings && reviewedHeadIsCurrent) {
                gateway.setPullLabels(ctx, prNumber, LabelMirror.pullLabelsFor(true, false, candidate.security()));
            }
        } else if (result.outcome() == Outcome.REQUEST_CHANGES) {
            int fixCount = store.countJobs(candidate.bugId(), JobKind.FIX);
            int maxFixAttempts = config.limits().maxFixAttempts();
            long reviewId = Math.abs((long) job.jobId().hashCode());

            T5FixReviewTrigger.Decision decision = T5FixReviewTrigger.evaluate(
                    new Ulid(clock).next(),
                    candidate,
                    prNumber,
                    reviewId,
                    Outcome.REQUEST_CHANGES,
                    fixCount,
                    maxFixAttempts);

            if (decision.action() == T5FixReviewTrigger.Action.QUEUE_FIX && decision.job().isPresent()) {
                store.run(Durability.NORMAL, writer -> {
                    writer.updateCandidate(candidate.bugId(), Optional.of(CandidateStatus.REVIEWING), CandidatePatch.status(CandidateStatus.FIXING));
                    NewJob fixJob = decision.job().get();
                    if (writer.insertJob(fixJob) == InsertJobResult.INSERTED) {
                        writer.appendEvent(NewEvent.of(EventTypes.JOB_QUEUED)
                                .bug(candidate.bugId())
                                .job(fixJob.jobId())
                                .with("kind", JobKind.FIX.wire())
                                .with("attempt", fixJob.attempt())
                                .with("reason", "review_request_changes"));
                    }
                    writer.appendEvent(new NewEvent(
                            EventTypes.STATUS_CHANGED,
                            Optional.of(candidate.bugId()),
                            Optional.of(job.jobId()),
                            Map.of("from", CandidateStatus.REVIEWING.wire(), "to", CandidateStatus.FIXING.wire(), "reason", "review_request_changes")
                    ));
                });
            } else {
                closeCandidatePr(candidate, prNumber, "Fix attempt ceiling (" + maxFixAttempts + ") reached");
            }
        } else if (result.outcome() == Outcome.REJECT) {
            closeCandidatePr(candidate, prNumber, "Review rejected backport: " + result.summary());
        }
    }

    // ---- FIX Result Processing

    private static NewEvent branchPushed(String bugId, String jobId, String branch, int prNumber, String headSha) {
        return NewEvent.of(EventTypes.BRANCH_PUSHED)
                .bug(bugId)
                .job(jobId)
                .with("branch", branch)
                .with("pr", prNumber)
                .with("head_sha", headSha);
    }

    private void processFixResult(Candidate candidate, Job job) {
        Optional<JobResult> resultOpt = parseJobResult(job);
        if (resultOpt.isEmpty()) {
            return;
        }
        JobResult result = resultOpt.get();
        if (candidate.prNumber().isEmpty() || candidate.branch().isEmpty()) {
            return;
        }
        int prNumber = candidate.prNumber().getAsInt();
        String branch = candidate.branch().get();
        OpContext ctx = OpContext.job(candidate.bugId(), job.jobId());

        if (result.outcome() == Outcome.READY) {
            String headSha = result.headSha().orElse("");
            if (!headSha.isBlank()) {
                gateway.pushBranch(ctx, branch, headSha, true);
                gateway.setPullLabels(ctx, prNumber, LabelMirror.pullLabelsFor(false, false, candidate.security()));
                store.run(Durability.NORMAL, writer -> {
                    writer.updateCandidate(candidate.bugId(), Optional.of(CandidateStatus.FIXING), CandidatePatch.status(CandidateStatus.PR_OPEN));
                    writer.appendEvent(branchPushed(candidate.bugId(), job.jobId(), branch, prNumber, headSha));
                    writer.appendEvent(new NewEvent(
                            EventTypes.STATUS_CHANGED,
                            Optional.of(candidate.bugId()),
                            Optional.of(job.jobId()),
                            Map.of("from", CandidateStatus.FIXING.wire(), "to", CandidateStatus.PR_OPEN.wire(), "reason", "fix_ready")
                    ));
                });
                queueReviewIfEligible(candidate.bugId(), prNumber, headSha);
            }
        } else if (result.outcome() == Outcome.CI_UNRELATED) {
            int retriggers = candidate.ciRetriggers();
            int maxRetriggers = config.limits().maxCiRetriggers();

            if (retriggers < maxRetriggers) {
                Optional<String> interruptedPush = recordedPushOf(candidate.bugId(), job.jobId());
                // Run the failed jobs of the head's CI run again: the head does not change
                String currentTip = interruptedPush.isPresent() ? "" : gateway.remoteBranch(branch).orElseThrow();
                if (interruptedPush.isEmpty()
                        && CiRerun.rerunFailedJobs(store, gateway, config, clock, ctx, prNumber, currentTip)) {
                    store.run(Durability.NORMAL, writer -> {
                        writer.updateCandidate(candidate.bugId(), Optional.of(CandidateStatus.FIXING),
                                CandidatePatch.status(CandidateStatus.PR_OPEN).setCiRetriggers(retriggers + 1));
                        writer.appendEvent(NewEvent.of(EventTypes.CI_RETRIGGER)
                                .bug(candidate.bugId())
                                .job(job.jobId())
                                .with("head_sha", currentTip)
                                .with("count", retriggers + 1)
                                .with("cause", "ci_unrelated")
                                .with("method", "rerun_failed_jobs"));
                        writer.appendEvent(new NewEvent(
                                EventTypes.STATUS_CHANGED,
                                Optional.of(candidate.bugId()),
                                Optional.of(job.jobId()),
                                Map.of("from", CandidateStatus.FIXING.wire(), "to", CandidateStatus.PR_OPEN.wire(), "reason", "ci_unrelated_retrigger")
                        ));
                    });
                    return;
                }
                // No completed run to re-run: push the empty retrigger commit, the one an interrupted push of this
                // job named, or a new one
                String newSha = interruptedPush.orElseGet(
                        () -> mirror.createEmptyCommit(currentTip, "Retrigger CI\n\nAssisted-by: IBM Bob"));
                gateway.pushBranch(ctx, branch, newSha, true);
                gateway.setPullLabels(ctx, prNumber, LabelMirror.pullLabelsFor(false, false, candidate.security()));

                store.run(Durability.NORMAL, writer -> {
                    writer.updateCandidate(candidate.bugId(), Optional.of(CandidateStatus.FIXING),
                            CandidatePatch.status(CandidateStatus.PR_OPEN).setCiRetriggers(retriggers + 1));
                    writer.appendEvent(branchPushed(candidate.bugId(), job.jobId(), branch, prNumber, newSha));
                    writer.appendEvent(NewEvent.of(EventTypes.CI_RETRIGGER)
                            .bug(candidate.bugId())
                            .job(job.jobId())
                            .with("head_sha", newSha)
                            .with("count", retriggers + 1)
                            .with("cause", "ci_unrelated"));
                    writer.appendEvent(new NewEvent(
                            EventTypes.STATUS_CHANGED,
                            Optional.of(candidate.bugId()),
                            Optional.of(job.jobId()),
                            Map.of("from", CandidateStatus.FIXING.wire(), "to", CandidateStatus.PR_OPEN.wire(), "reason", "ci_unrelated_retrigger")
                    ));
                });
            } else {
                closeCandidatePr(candidate, prNumber, "CI retrigger limit reached");
            }
        } else if (result.outcome() == Outcome.CANNOT_BACKPORT) {
            gateway.closePull(ctx, prNumber, "Cannot backport: " + result.summary());
            store.run(Durability.NORMAL, writer -> writer.appendEvent(NewEvent.of(EventTypes.PR_CLOSED)
                    .bug(candidate.bugId())
                    .job(job.jobId())
                    .with("pr", prNumber)
                    .with("reason", "cannot_backport")));
            handleCannotBackport(candidate, job, result, Optional.of(branch));
        } else {
            closeCandidatePr(candidate, prNumber, "Fix failed: " + result.summary());
        }
    }

    /** Records the {@code review_posted} event of a job once: the fact that its review is on the PR. */
    public void recordReviewPosted(String bugId, String jobId, int prNumber, String headSha) {
        store.run(Durability.NORMAL, writer -> {
            for (Event event : writer.eventsOf(bugId, EVENT_SCAN)) {
                if (EventTypes.REVIEW_POSTED.equals(event.type()) && event.jobId().filter(jobId::equals).isPresent()) {
                    return;
                }
            }
            writer.appendEvent(NewEvent.of(EventTypes.REVIEW_POSTED)
                    .bug(bugId)
                    .job(jobId)
                    .with("pr", prNumber)
                    .with("head_sha", headSha));
        });
    }

    /**
     * @param prBranch the branch of the PR that a {@code fix} job just closed, if any. When the candidate goes back to
     *                 waiting on prerequisites the branch is deleted and {@code branch}/{@code pr_number} are cleared,
     *                 so that the author job of T2 starts afresh once the prerequisites are merged.
     */
    private void handleCannotBackport(Candidate candidate, Job job, JobResult result, Optional<String> prBranch) {
        store.run(Durability.NORMAL, writer -> {
            boolean isSecurity = candidate.security();
            PrerequisiteResolution resolution = prereqService.resolvePrerequisites(
                    writer,
                    candidate.bugId(),
                    result.prerequisites(),
                    isSecurity);

            if (resolution.status() == PrerequisiteResolution.Status.BLOCKED) {
                CandidatePatch patch = CandidatePatch.status(CandidateStatus.BLOCKED);
                if (prBranch.isPresent()) {
                    gateway.deleteBranch(OpContext.bug(candidate.bugId()), prBranch.get());
                    patch.clearBranch().clearPrNumber();
                }
                writer.updateCandidate(candidate.bugId(), Optional.empty(), patch);
                writer.appendEvent(new NewEvent(
                        EventTypes.STATUS_CHANGED,
                        Optional.of(candidate.bugId()),
                        Optional.of(job.jobId()),
                        Map.of("to", CandidateStatus.BLOCKED.wire(), "reason", "cannot_backport_blocked_on_prerequisites")
                ));
            } else {
                String reason = resolution.failureReason().orElse("cannot_backport");
                writer.updateCandidate(candidate.bugId(), Optional.empty(), CandidatePatch.status(CandidateStatus.FAILED).setFailureReason(reason));
                cancelActiveJobs(writer, candidate.bugId(), reason);
                writer.appendEvent(new NewEvent(
                        EventTypes.STATUS_CHANGED,
                        Optional.of(candidate.bugId()),
                        Optional.of(job.jobId()),
                        Map.of("to", CandidateStatus.FAILED.wire(), "reason", reason)
                ));
                closeCandidateIssue(candidate.bugId(), CandidateStatus.FAILED, reason);
            }
        });
    }

    private void queueReviewIfEligible(String bugId, int prNumber, String headSha) {
        Optional<Candidate> candOpt = store.candidate(bugId);
        if (candOpt.isEmpty()) {
            return;
        }
        Candidate candidate = candOpt.get();
        Optional<Job> latestReview = store.latestJob(bugId, JobKind.REVIEW);
        Optional<String> lastReviewedSha = latestReview.flatMap(this::parseJobResult).flatMap(JobResult::headSha);

        String jobId = new Ulid(clock).next();
        Optional<NewJob> reviewJob = T4ReviewTrigger.evaluate(
                jobId,
                candidate,
                prNumber,
                headSha,
                lastReviewedSha,
                false);

        if (reviewJob.isPresent()) {
            store.run(Durability.NORMAL, writer -> {
                InsertJobResult res = writer.insertJob(reviewJob.get());
                if (res == InsertJobResult.INSERTED) {
                    writer.updateCandidate(bugId, Optional.of(CandidateStatus.PR_OPEN), CandidatePatch.status(CandidateStatus.REVIEWING));
                    writer.appendEvent(new NewEvent(
                            EventTypes.JOB_QUEUED,
                            Optional.of(bugId),
                            Optional.of(jobId),
                            Map.of("kind", JobKind.REVIEW.wire(), "attempt", "1", "head_sha", headSha)
                    ));
                    writer.appendEvent(new NewEvent(
                            EventTypes.STATUS_CHANGED,
                            Optional.of(bugId),
                            Optional.of(jobId),
                            Map.of("from", CandidateStatus.PR_OPEN.wire(), "to", CandidateStatus.REVIEWING.wire(), "reason", "review_queued")
                    ));
                }
            });
        }
    }

    private void closeCandidatePr(Candidate candidate, int prNumber, String reason) {
        OpContext ctx = OpContext.bug(candidate.bugId());
        gateway.closePull(ctx, prNumber, reason);
        store.run(Durability.NORMAL, writer -> {
            writer.updateCandidate(candidate.bugId(), Optional.empty(), CandidatePatch.status(CandidateStatus.CLOSED).setFailureReason(reason));
            cancelActiveJobs(writer, candidate.bugId(), reason);
            writer.appendEvent(new NewEvent(
                    EventTypes.STATUS_CHANGED,
                    Optional.of(candidate.bugId()),
                    Optional.empty(),
                    Map.of("to", CandidateStatus.CLOSED.wire(), "reason", reason)
            ));
            writer.appendEvent(NewEvent.of(EventTypes.PR_CLOSED)
                    .bug(candidate.bugId())
                    .with("pr", prNumber)
                    .with("reason", reason));
        });
        closeCandidateIssue(candidate.bugId(), CandidateStatus.CLOSED, reason);
    }

    private void failCandidate(Candidate candidate, String reason) {
        store.run(Durability.NORMAL, writer -> {
            writer.updateCandidate(candidate.bugId(), Optional.empty(), CandidatePatch.status(CandidateStatus.FAILED).setFailureReason(reason));
            cancelActiveJobs(writer, candidate.bugId(), reason);
            writer.appendEvent(new NewEvent(
                    EventTypes.STATUS_CHANGED,
                    Optional.of(candidate.bugId()),
                    Optional.empty(),
                    Map.of("to", CandidateStatus.FAILED.wire(), "reason", reason)
            ));
        });
        closeCandidateIssue(candidate.bugId(), CandidateStatus.FAILED, reason);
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

    /**
     * Closes the candidate's GitHub issue when entering a terminal state.
     */
    public void closeCandidateIssue(String bugId, CandidateStatus terminalStatus, String reason) {
        Optional<Candidate> candOpt = store.candidate(bugId);
        if (candOpt.isEmpty() || candOpt.get().issueNumber().isEmpty()) {
            return;
        }
        int issueNumber = candOpt.get().issueNumber().getAsInt();
        OpContext ctx = OpContext.bug(bugId);

        String statusLabel = "status:" + terminalStatus.wire();
        gateway.setIssueLabels(ctx, issueNumber, Set.of(statusLabel));

        IssueUpdate.Reason issueReason = (terminalStatus == CandidateStatus.MERGED)
                ? IssueUpdate.Reason.COMPLETED
                : IssueUpdate.Reason.NOT_PLANNED;

        gateway.updateIssue(ctx, issueNumber, IssueUpdate.close(issueReason));
    }

    private Optional<JobResult> parseJobResult(Job job) {
        if (job.resultJson().isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(JobContract.parseResult(job.resultJson().get()));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private static String sanitizeSlug(String title) {
        String slug = title.toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        return slug.length() > 30 ? slug.substring(0, 30) : slug;
    }
}
