package jchaos.recovery.reconcile;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import jchaos.config.JchaosConfig;
import jchaos.config.Mode;
import jchaos.github.GitHubGateway;
import jchaos.github.IssueSnapshot;
import jchaos.github.Labels;
import jchaos.github.Markers;
import jchaos.github.OpContext;
import jchaos.github.PullSnapshot;
import jchaos.github.ReviewSnapshot;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.ops.AlertEngine;
import jchaos.publish.LabelMirror;
import jchaos.publish.Publisher;
import jchaos.publish.Templates;
import jchaos.store.CiRun;
import jchaos.release.ReleaseOrchestrator;
import jchaos.release.ReleaseRecord;
import jchaos.release.ReleaseState;
import jchaos.release.Schedule;
import jchaos.release.ScheduledRelease;
import jchaos.release.bump.VersionBumpService;
import jchaos.pr.ResultProcessor;
import jchaos.result.JobContract;
import jchaos.result.JobResult;
import jchaos.result.Outcome;
import jchaos.store.Candidate;
import jchaos.store.CandidatePatch;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.Intent;
import jchaos.store.Job;
import jchaos.store.NewEvent;
import jchaos.store.StateStore;
import jchaos.supervisor.ContainerSupervisor;
import org.jboss.logging.Logger;

/**
 * Recovery step 6 (architecture 3.4.3): compares SQLite with GitHub and completes the step that a crash interrupted,
 * one method per group of rows of the table of 3.4.4 (see {@link ReconcileRow}).
 *
 * <p>The gateway's write operations look the object up before they create it, and record an {@code intent} first, so
 * a repeated operation adopts what the crashed run left. This class decides <em>whether</em> to repeat an operation
 * and records what GitHub already has. It never force-pushes, moves a tag or deletes a branch that holds other
 * commits.
 *
 * <p>In stage mode the rows that push, open a PR, review, merge or tag are skipped: only the issue rows (5, 6) and
 * the label row (20) apply. A failure on one candidate or release is logged by its class and counted, and the others
 * are still reconciled.
 */
@ApplicationScoped
public class GitHubReconciler {

    private static final Logger LOG = Logger.getLogger(GitHubReconciler.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int EVENT_SCAN = 500;
    private static final Set<CandidateStatus> WITH_PR = EnumSet.of(
            CandidateStatus.PR_OPEN, CandidateStatus.REVIEWING, CandidateStatus.FIXING, CandidateStatus.MERGING);

    private final StateStore store;
    private final GitHubGateway gateway;
    private final ContainerSupervisor supervisor;
    private final ResultProcessor results;
    private final Publisher publisher;
    private final LabelMirror labelMirror;
    private final ReleaseOrchestrator releases;
    private final VersionBumpService bumps;
    private final AlertEngine alerts;
    private final JchaosConfig config;

    @Inject
    public GitHubReconciler(
            StateStore store,
            GitHubGateway gateway,
            ContainerSupervisor supervisor,
            ResultProcessor results,
            Publisher publisher,
            LabelMirror labelMirror,
            ReleaseOrchestrator releases,
            VersionBumpService bumps,
            AlertEngine alerts,
            JchaosConfig config) {
        this.store = store;
        this.gateway = gateway;
        this.supervisor = supervisor;
        this.results = results;
        this.publisher = publisher;
        this.labelMirror = labelMirror;
        this.releases = releases;
        this.bumps = bumps;
        this.alerts = alerts;
        this.config = config;
    }

    /** Runs every row once. Idempotent: a second run right after the first applies nothing. */
    public synchronized ReconcileReport reconcile() {
        boolean production = config.mode() == Mode.PRODUCTION;
        Tally tally = new Tally();

        for (Candidate candidate : store.candidatesByStatus(EnumSet.allOf(CandidateStatus.class))) {
            guarded(tally, () -> reconcileIssue(candidate, tally));
            if (production && !candidate.status().isTerminal()) {
                guarded(tally, () -> reconcileInFlight(candidate, tally));
            }
            if (production && candidate.status() == CandidateStatus.MERGED) {
                guarded(tally, () -> reconcileMergeAftermath(candidate, tally));
            }
            if (!candidate.status().isTerminal()) {
                guarded(tally, () -> reconcileLabels(candidate, tally));
            }
        }
        if (production) {
            for (ScheduledRelease release : schedule().entries()) {
                guarded(tally, () -> reconcileRelease(release.tag(), tally));
                guarded(tally, () -> reconcileBump(release.tag(), tally));
            }
        }
        guarded(tally, this::closeResolvedIntents);
        return tally.report();
    }

    // ---- candidates

    /** Rows 5 and 6: a candidate without {@code issue_number}. The Publication Loop does the same in every pass. */
    private void reconcileIssue(Candidate candidate, Tally tally) {
        if (candidate.issueNumber().isPresent()) {
            return;
        }
        Markers.BackportMarker marker = new Markers.BackportMarker(candidate.bugId(), candidate.upstreamCommit());
        boolean exists = gateway.findIssueByMarker(marker).isPresent();
        publisher.ensureCandidateIssue(OpContext.bug(candidate.bugId()), candidate);
        tally.add(exists ? ReconcileRow.ISSUE_ADOPT : ReconcileRow.ISSUE_CREATE);
    }

    private void reconcileInFlight(Candidate candidate, Tally tally) {
        if (candidate.status() == CandidateStatus.AUTHORING) {
            reconcileAuthoring(candidate, tally);
        }
        if (WITH_PR.contains(candidate.status()) && candidate.prNumber().isPresent()) {
            if (reconcileMerge(candidate, tally)) {
                return;
            }
        }
        if (candidate.status() == CandidateStatus.REVIEWING) {
            reconcileReview(candidate, tally);
        } else if (candidate.status() == CandidateStatus.FIXING) {
            reconcileRetrigger(candidate, tally);
        }
    }

    /** Rows 1 to 4: an {@code AUTHORING} candidate whose author job finished with a {@code READY} result. */
    private void reconcileAuthoring(Candidate candidate, Tally tally) {
        Optional<Job> latest = store.latestJob(candidate.bugId(), JobKind.AUTHOR)
                .filter(job -> job.state() == JobState.SUCCEEDED);
        Optional<String> head = latest.flatMap(this::resultOf)
                .filter(result -> result.outcome() == Outcome.READY)
                .flatMap(JobResult::headSha);
        if (head.isEmpty()) {
            return;
        }
        String branch = results.branchFor(candidate);
        Optional<String> remote = gateway.remoteBranch(branch);
        if (remote.isEmpty()) {
            // Row 1: the pre-push checks and the push are in the result processor. The intake ref comes first.
            if (supervisor.restoreIntakeRef(latest.get()) == ContainerSupervisor.Restored.REQUEUED) {
                tally.add(ReconcileRow.AUTHOR_PUSH);
                return;
            }
            results.processCandidate(candidate);
            tally.add(ReconcileRow.AUTHOR_PUSH);
        } else if (!remote.get().equals(head.get())) {
            // Row 4: never force-push. The result processor requeues the author job (no attempt consumed).
            results.processCandidate(candidate);
            tally.add(ReconcileRow.STALE_BRANCH);
        } else {
            boolean pullExists = gateway.findPullByHead(branch).isPresent();
            results.processCandidate(candidate);
            tally.add(pullExists ? ReconcileRow.AUTHOR_ADOPT_PR : ReconcileRow.AUTHOR_OPEN_PR);
        }
    }

    /**
     * Rows 7 and 8: the PR of a candidate in a state with a PR. The merge train never sets {@code MERGING} (it merges
     * from {@code REVIEWING} and {@code PR_OPEN}), so a merged PR counts for every state that has a PR.
     *
     * @return whether the candidate was merged and is done
     */
    private boolean reconcileMerge(Candidate candidate, Tally tally) {
        Optional<PullSnapshot> pull = gateway.pull(candidate.prNumber().getAsInt());
        if (pull.isEmpty()) {
            return false;
        }
        if (pull.get().merged()) {
            results.recordMerged(candidate, pull.get().mergeCommitSha().orElse(pull.get().headSha()));
            tally.add(ReconcileRow.MERGE_RECORDED);
            return true;
        }
        if (pull.get().open() && candidate.status() == CandidateStatus.MERGING) {
            store.run(Durability.NORMAL, writer -> {
                writer.updateCandidate(
                        candidate.bugId(), Optional.of(CandidateStatus.MERGING), CandidatePatch.status(CandidateStatus.REVIEWING));
                writer.appendEvent(NewEvent.of(EventTypes.STATUS_CHANGED)
                        .bug(candidate.bugId())
                        .with("from", CandidateStatus.MERGING.wire())
                        .with("to", CandidateStatus.REVIEWING.wire())
                        .with("reason", "recovery_merge_not_done"));
            });
            tally.add(ReconcileRow.MERGE_PENDING);
        }
        return false;
    }

    /**
     * Row 7 for a merge that was recorded and then interrupted: the {@code merged} status is final, but the issue is
     * still open or the branch is still there. The result processor closes the one and deletes the other.
     */
    private void reconcileMergeAftermath(Candidate candidate, Tally tally) {
        boolean issueOpen = candidate.issueNumber().isPresent()
                && gateway.issue(candidate.issueNumber().getAsInt()).map(IssueSnapshot::open).orElse(false);
        boolean branchLeft = candidate.branch().flatMap(gateway::remoteBranch).isPresent();
        if (issueOpen || branchLeft) {
            results.finishMerged(candidate);
            tally.add(ReconcileRow.MERGE_RECORDED);
        }
    }


    /** Row 9: the daemon's own review of the job's head is on the PR, but no {@code review_posted} event records it. */
    private void reconcileReview(Candidate candidate, Tally tally) {
        if (candidate.prNumber().isEmpty()) {
            return;
        }
        Optional<Job> latest = store.latestJob(candidate.bugId(), JobKind.REVIEW)
                .filter(job -> job.state() == JobState.SUCCEEDED);
        Optional<String> head = latest.flatMap(this::resultOf).flatMap(JobResult::headSha);
        if (head.isEmpty() || hasEvent(candidate.bugId(), EventTypes.REVIEW_POSTED, latest.get().jobId())) {
            return;
        }
        String login = gateway.authenticatedLogin();
        boolean posted = gateway.reviews(candidate.prNumber().getAsInt()).stream()
                .anyMatch((ReviewSnapshot review) -> review.commitSha().equals(head.get()) && review.authorLogin().equals(login));
        if (posted) {
            results.recordReviewPosted(candidate.bugId(), latest.get().jobId(), candidate.prNumber().getAsInt(), head.get());
            tally.add(ReconcileRow.REVIEW_RECORDED);
        }
    }

    /**
     * Row 19: the {@code CI_UNRELATED} result of a fix job. The result processor pushes the retrigger commit the
     * interrupted push named (or, with no recorded push, a new one), and counts the retrigger once.
     */
    private void reconcileRetrigger(Candidate candidate, Tally tally) {
        boolean unrelated = store.latestJob(candidate.bugId(), JobKind.FIX)
                .filter(job -> job.state() == JobState.SUCCEEDED)
                .flatMap(this::resultOf)
                .filter(result -> result.outcome() == Outcome.CI_UNRELATED)
                .isPresent();
        if (unrelated) {
            results.processCandidate(candidate);
            tally.add(ReconcileRow.RETRIGGER);
        }
    }

    /** Row 20: SQLite wins over the {@code status:*} labels of the issue and system-owned PR labels. */
    private void reconcileLabels(Candidate candidate, Tally tally) {
        if (candidate.issueNumber().isPresent()) {
            Candidate current = store.candidate(candidate.bugId()).orElse(candidate);
            if (!current.status().isTerminal()) {
                int number = current.issueNumber().orElse(candidate.issueNumber().getAsInt());
                gateway.issue(number).ifPresent(issue -> {
                    Set<String> status = issue.labels().stream().filter(Labels.STATUS_LABELS::contains).collect(Collectors.toSet());
                    if (!status.equals(Set.of(current.status().label()))) {
                        gateway.setIssueLabels(OpContext.bug(current.bugId()), number, labelMirror.computeLabels(current));
                        tally.add(ReconcileRow.LABELS);
                    }
                });
            }
        }
        if (candidate.prNumber().isPresent() && config.mode() == Mode.PRODUCTION) {
            int prNumber = candidate.prNumber().getAsInt();
            gateway.pull(prNumber).ifPresent(pull -> {
                String headSha = pull.headSha();
                Optional<CiRun> ciRunOpt = store.ciRun(prNumber, headSha);
                boolean waived = ciRunOpt.isPresent() && ciRunOpt.get().waiverJobId().isPresent();
                if (waived) {
                    String commentKey = "ci-waiver:" + headSha;
                    Optional<Job> waiverJob = store.job(ciRunOpt.get().waiverJobId().get());
                    if (waiverJob.isPresent() && waiverJob.get().resultJson().isPresent()) {
                        JobResult res = JobContract.parseResult(waiverJob.get().resultJson().get());
                        String body = Templates.ciWaiverBody(res);
                        gateway.ensureComment(OpContext.bug(candidate.bugId()), prNumber, commentKey, body);
                    }
                }
                boolean approved = pull.labels().contains(Labels.REVIEW_APPROVED);
                Optional<Job> latestReview = store.latestJob(candidate.bugId(), JobKind.REVIEW)
                        .filter(j -> j.state() == JobState.SUCCEEDED);
                if (latestReview.isPresent()) {
                    Optional<JobResult> revRes = latestReview.flatMap(this::resultOf);
                    approved = revRes.filter(r -> r.outcome() == Outcome.APPROVE && r.headSha().filter(headSha::equals).isPresent()).isPresent();
                }
                Set<String> expected = LabelMirror.pullLabelsFor(approved, waived, candidate.security());
                Set<String> actual = pull.labels().stream().filter(Labels::isSystemOwned).collect(Collectors.toSet());
                if (!actual.equals(expected)) {
                    gateway.setPullLabels(OpContext.bug(candidate.bugId()), prNumber, expected);
                    tally.add(ReconcileRow.LABELS);
                }
            });
        }
    }

    // ---- releases

    /** Rows 10 to 15, for one entry of the schedule. */
    private void reconcileRelease(String tag, Tally tally) {
        Optional<ReleaseRecord> record = releases.readReleaseRecord(tag);
        if (record.isEmpty()) {
            reconcileReleaseBranch(tag, tally);
            return;
        }
        ReleaseRecord current = record.get();
        if (current.state() == ReleaseState.CUT) {
            // The branch is recorded but the release job is not: finish the cut (row 11)
            releases.completeCut(tag, current.releaseBranch(), current.baseSha());
            tally.add(ReconcileRow.RELEASE_BRANCH_RECORD);
        } else if (current.state() == ReleaseState.VERIFYING && intentOf(tag, "push_tag", tag).isPresent()) {
            reconcileTag(tag, current, tally);
        }
    }

    /** Rows 10 to 12: the release branch {@code intent} has no result (no {@code release:<tag>} record). */
    private void reconcileReleaseBranch(String tag, Tally tally) {
        Optional<Pushed> pushed = pushIntentOf(tag, "release/");
        if (pushed.isEmpty()) {
            return;
        }
        OpContext ctx = OpContext.bug(tag);
        Optional<String> remote = gateway.remoteBranch(pushed.get().branch());
        if (remote.isEmpty()) {
            gateway.pushBranch(ctx, pushed.get().branch(), pushed.get().sha(), false);
            releases.completeCut(tag, pushed.get().branch(), pushed.get().sha());
            tally.add(ReconcileRow.RELEASE_BRANCH_PUSH);
        } else if (remote.get().equals(pushed.get().sha())) {
            releases.completeCut(tag, pushed.get().branch(), pushed.get().sha());
            tally.add(ReconcileRow.RELEASE_BRANCH_RECORD);
        } else {
            alerts.raiseAlert(
                    ctx,
                    "release_branch_conflict",
                    "Release branch " + pushed.get().branch() + " exists at another commit than " + pushed.get().sha(),
                    "release_branch_conflict:" + tag);
            tally.add(ReconcileRow.RELEASE_BRANCH_CONFLICT);
        }
    }

    /** Rows 13 to 15: the tag {@code intent} of a release that is still {@code verifying}. */
    private void reconcileTag(String tag, ReleaseRecord record, Tally tally) {
        Optional<String> remote = gateway.remoteTag(tag);
        if (!releases.reconcileTag(tag)) {
            return;
        }
        if (remote.isEmpty()) {
            if (gateway.remoteTag(tag).isPresent()) {
                tally.add(ReconcileRow.TAG_CREATE);
            }
        } else if (remote.get().equals(record.baseSha())) {
            tally.add(ReconcileRow.TAG_RECORD);
        } else {
            tally.add(ReconcileRow.TAG_CONFLICT);
        }
    }

    /** Rows 16 to 18: the version-bump branch {@code intent} has no {@code release_bump:<tag>} record. */
    private void reconcileBump(String tag, Tally tally) {
        if (bumps.readBumpRecord(tag).isPresent()) {
            return;
        }
        Optional<Pushed> pushed = pushIntentOf(tag, "release-prep/");
        if (pushed.isEmpty()) {
            return;
        }
        Optional<String> remote = gateway.remoteBranch(pushed.get().branch());
        boolean pullExists = gateway.findPullByHead(pushed.get().branch()).isPresent();
        if (!bumps.completeBump(tag, pushed.get().branch(), pushed.get().sha())) {
            return;
        }
        if (remote.isEmpty()) {
            tally.add(ReconcileRow.BUMP_PUSH);
        } else {
            tally.add(pullExists ? ReconcileRow.BUMP_RECORD : ReconcileRow.BUMP_OPEN_PR);
        }
    }

    // ---- intents

    /** A {@code push_branch} intent: the branch and the commit of its target {@code <branch>:<sha>}. */
    private record Pushed(String branch, String sha) {}

    /** The newest {@code push_branch} intent of {@code bugId} for a branch that starts with {@code prefix}. */
    private Optional<Pushed> pushIntentOf(String bugId, String prefix) {
        for (Event event : store.eventsOf(bugId, EVENT_SCAN)) {
            if (EventTypes.INTENT.equals(event.type())) {
                JsonNode detail = detail(event);
                String target = detail.path("target").asText();
                int colon = target.lastIndexOf(':');
                if ("push_branch".equals(detail.path("action").asText()) && target.startsWith(prefix) && colon > 0) {
                    return Optional.of(new Pushed(target.substring(0, colon), target.substring(colon + 1)));
                }
            }
        }
        return Optional.empty();
    }

    private Optional<Event> intentOf(String bugId, String action, String target) {
        return store.eventsOf(bugId, EVENT_SCAN).stream()
                .filter(event -> EventTypes.INTENT.equals(event.type()))
                .filter(event -> action.equals(detail(event).path("action").asText())
                        && target.equals(detail(event).path("target").asText()))
                .findFirst();
    }

    /**
     * Pairs the {@code intent} events whose object GitHub now has (the branch at the commit, the tag, the PR of the
     * head branch) with an {@code intent_done} event, so they are not looked at again. The others stay open.
     */
    private void closeResolvedIntents() {
        for (Event open : store.openIntents()) {
            JsonNode detail = detail(open);
            String action = detail.path("action").asText();
            String target = detail.path("target").asText();
            boolean resolved = switch (action) {
                case "push_branch" -> {
                    int colon = target.lastIndexOf(':');
                    yield colon > 0 && gateway.remoteBranch(target.substring(0, colon)).filter(target.substring(colon + 1)::equals).isPresent();
                }
                case "push_tag" -> gateway.remoteTag(target).isPresent();
                case "ensure_pull" -> gateway.findPullByHead(target).isPresent();
                default -> false;
            };
            if (resolved) {
                store.run(Durability.FULL, writer -> writer.appendEvent(new NewEvent(
                        EventTypes.INTENT_DONE,
                        open.bugId(),
                        open.jobId(),
                        Map.of(Intent.INTENT_FIELD, open.id(), "action", action, "target", target, "result", "reconciled"))));
            }
        }
    }

    // ---- helpers

    private Schedule schedule() {
        return Schedule.of(config.release().schedule(), config.repo().tagPrefix().orElse(""), config.scan().since());
    }

    private Optional<JobResult> resultOf(Job job) {
        try {
            return job.resultJson().map(JobContract::parseResult);
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private boolean hasEvent(String bugId, String type, String jobId) {
        return store.eventsOf(bugId, EVENT_SCAN).stream()
                .anyMatch(event -> type.equals(event.type()) && event.jobId().filter(jobId::equals).isPresent());
    }

    private static JsonNode detail(Event event) {
        try {
            return JSON.readTree(event.detailJson().orElse("{}"));
        } catch (JsonProcessingException e) {
            return JSON.createObjectNode();
        }
    }

    private static void guarded(Tally tally, Runnable work) {
        try {
            work.run();
        } catch (RuntimeException e) {
            LOG.warnf("reconciliation failed: %s", e.getClass().getSimpleName());
            tally.failures++;
        }
    }

    /** The counts of one run. */
    private static final class Tally {
        private final Map<ReconcileRow, Integer> done = new EnumMap<>(ReconcileRow.class);
        private int failures;

        void add(ReconcileRow row) {
            done.merge(row, 1, Integer::sum);
        }

        ReconcileReport report() {
            return new ReconcileReport(done, failures);
        }
    }
}
