package jchaos.release;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import jchaos.config.JchaosConfig;
import jchaos.config.Mode;
import jchaos.git.MirrorManager;
import jchaos.github.GitHubGateway;
import jchaos.github.IssueSnapshot;
import jchaos.github.OpContext;
import jchaos.github.RerunResult;
import jchaos.github.WorkflowRun;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.Ulid;
import jchaos.ops.AlertEngine;
import jchaos.publish.Templates;
import jchaos.model.CandidateStatus;
import jchaos.release.bump.VersionNumbers;
import jchaos.store.Candidate;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.InsertJobResult;
import jchaos.store.Job;
import jchaos.store.NewEvent;
import jchaos.store.NewJob;
import jchaos.store.StateStore;
import org.jboss.logging.Logger;

/**
 * Orchestrates scheduled releases, parallel CI & build verification, tagging, and operator release-verify (architecture 5.4).
 */
@ApplicationScoped
public class ReleaseOrchestrator {

    private static final Logger LOG = Logger.getLogger(ReleaseOrchestrator.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String VERIFICATION_SUMMARY = "Release job and CI build & tests all passed successfully.";

    private final StateStore store;
    private final GitHubGateway gateway;
    private final MirrorManager mirror;
    private final AlertEngine alertEngine;
    private final JchaosConfig config;
    private final Clock clock;

    @Inject
    public ReleaseOrchestrator(
            StateStore store,
            GitHubGateway gateway,
            MirrorManager mirror,
            AlertEngine alertEngine,
            JchaosConfig config,
            Clock clock) {
        this.store = store;
        this.gateway = gateway;
        this.mirror = mirror;
        this.alertEngine = alertEngine;
        this.config = config;
        this.clock = clock;
    }

    /**
     * Executes one release orchestration cycle pass.
     */
    public void processReleases() {
        if (config.mode() != Mode.PRODUCTION) {
            return;
        }

        Instant now = clock.instant();
        Schedule schedule = Schedule.of(
                config.release().schedule(),
                config.repo().tagPrefix().orElse(""),
                config.scan().since()
        );

        // 1. Evaluate schedule decision
        Schedule.Decision decision = schedule.evaluate(now, this::isReleaseRecorded);

        // Handle missed releases
        for (ScheduledRelease missed : decision.missed()) {
            recordMissed(missed);
        }

        // Handle active due release
        if (decision.release().isPresent()) {
            ScheduledRelease due = decision.release().get();
            handleDueRelease(due, now);
        }

        // 2. Process in-flight verification for active releases
        verifyActiveReleases(schedule, now);
    }

    private void recordMissed(ScheduledRelease missed) {
        ReleaseRecord record = new ReleaseRecord(ReleaseState.MISSED, null, null, null, null, null);
        saveReleaseRecord(missed.tag(), record);
        store.run(Durability.NORMAL, writer -> {
            writer.appendEvent(new NewEvent(
                    EventTypes.STATUS_CHANGED,
                    Optional.of(missed.tag()),
                    Optional.empty(),
                    Map.of("release", missed.tag(), "state", ReleaseState.MISSED.name().toLowerCase())
            ));
            writer.appendEvent(NewEvent.of(EventTypes.RELEASE_MISSED).bug(missed.tag()).with("tag", missed.tag()));
        });
        LOG.info("Recorded missed release for tag " + missed.tag());
    }

    private void handleDueRelease(ScheduledRelease due, Instant now) {
        String tag = due.tag();
        Optional<ReleaseRecord> existing = readReleaseRecord(tag);
        if (existing.isPresent()) {
            return;
        }

        OpContext ctx = OpContext.bug(tag);

        // Check if remote tag already exists -> TAG_CONFLICT
        if (gateway.remoteTag(tag).isPresent()) {
            ReleaseRecord conflictRecord = new ReleaseRecord(ReleaseState.TAG_CONFLICT, null, null, null, tag, "tag_conflict");
            saveReleaseRecord(tag, conflictRecord);
            alertEngine.raiseAlert(ctx, "tag_conflict", "Release tag " + tag + " already exists on remote repository", "tag_conflict:" + tag);
            return;
        }

        String baseSha = mirror.resolve(mirror.originBase()).orElse("");
        if (baseSha.isBlank()) {
            LOG.warn("Cannot cut release " + tag + ": origin base SHA is empty");
            return;
        }

        String shortSha = baseSha.substring(0, Math.min(12, baseSha.length()));
        String releaseBranch = "release/" + tag + "-" + shortSha;

        // Cut release branch at baseSha
        gateway.pushBranch(ctx, releaseBranch, baseSha, false);
        completeCut(tag, releaseBranch, baseSha);
    }

    /**
     * Records a release branch that exists at {@code baseSha}: the {@code cut} state, the release job (T9) unless one
     * was queued already, and the {@code verifying} state. Every part is idempotent, so the recovery pass (3.4.4 rows
     * 10 and 11) calls this for a cut that a crash interrupted.
     */
    public void completeCut(String tag, String releaseBranch, String baseSha) {
        boolean alreadyVerifying = readReleaseRecord(tag).filter(r -> r.state() == ReleaseState.VERIFYING).isPresent();
        saveReleaseRecord(tag, new ReleaseRecord(ReleaseState.CUT, releaseBranch, baseSha, null, null, null));

        // Dispatch release job (T9)
        if (store.latestJob(tag, JobKind.RELEASE).isEmpty()) {
            String jobId = new Ulid(clock).next();
            NewJob releaseJob = new NewJob(jobId, tag, JobKind.RELEASE, tag + baseSha, 1);
            store.run(Durability.NORMAL, writer -> {
                writer.insertJob(releaseJob);
                writer.appendEvent(new NewEvent(
                        EventTypes.JOB_QUEUED,
                        Optional.of(tag),
                        Optional.of(jobId),
                        Map.of("kind", JobKind.RELEASE.wire(), "attempt", 1, "base_sha", baseSha)
                ));
            });
        }

        saveReleaseRecord(tag, new ReleaseRecord(ReleaseState.VERIFYING, releaseBranch, baseSha, null, null, null));
        if (!alreadyVerifying) {
            store.run(Durability.NORMAL, writer -> writer.appendEvent(NewEvent.of(EventTypes.RELEASE_BRANCH_CUT)
                    .bug(tag)
                    .with("tag", tag)
                    .with("base_sha", baseSha)
                    .with("branch", releaseBranch)));
            recordVerifying(tag, releaseBranch, baseSha);
        }
        LOG.info("Cut release branch " + releaseBranch + " at base SHA " + baseSha + " and queued release job for " + tag);
    }

    /**
     * Recovery of a release whose tag step was interrupted (3.4.4 rows 13 to 15): a tag on {@code origin} at the base
     * commit finishes the release, a tag elsewhere is a {@code tag_conflict}, and an absent tag is created if the
     * release job and the CI run both succeeded.
     *
     * @return whether the release was in the {@code cut} or {@code verifying} state and was looked at
     */
    public boolean reconcileTag(String tag) {
        Optional<ReleaseRecord> recordOpt = readReleaseRecord(tag);
        if (recordOpt.isEmpty()
                || (recordOpt.get().state() != ReleaseState.CUT && recordOpt.get().state() != ReleaseState.VERIFYING)) {
            return false;
        }
        Schedule schedule = Schedule.of(
                config.release().schedule(), config.repo().tagPrefix().orElse(""), config.scan().since());
        Optional<ScheduledRelease> rel = schedule.entries().stream().filter(e -> e.tag().equals(tag)).findFirst();
        if (rel.isEmpty()) {
            return false;
        }
        ReleaseRecord record = recordOpt.get();
        Optional<String> remote = gateway.remoteTag(tag);
        if (remote.isPresent()) {
            onRemoteTag(rel.get(), record, remote.get(), OpContext.bug(tag));
        } else {
            verifySingleRelease(rel.get(), record, clock.instant());
        }
        return true;
    }

    private void verifyActiveReleases(Schedule schedule, Instant now) {
        for (ScheduledRelease rel : schedule.entries()) {
            Optional<ReleaseRecord> recordOpt = readReleaseRecord(rel.tag());
            if (recordOpt.isEmpty()) {
                continue;
            }
            ReleaseRecord record = recordOpt.get();
            if (record.state() != ReleaseState.CUT && record.state() != ReleaseState.VERIFYING) {
                continue;
            }

            verifySingleRelease(rel, record, now);
        }
    }

    private void verifySingleRelease(ScheduledRelease rel, ReleaseRecord record, Instant now) {
        String tag = rel.tag();
        String releaseBranch = record.releaseBranch();
        String baseSha = record.baseSha();
        OpContext ctx = OpContext.bug(tag);

        // 1. Check CI verification

        List<WorkflowRun> runs = gateway.workflowRuns(baseSha, Optional.of(releaseBranch)).value().orElse(List.of());
        Optional<WorkflowRun> releaseRunOpt = runs.stream()
                .filter(r -> releaseBranch.equals(r.headBranch()))
                .findFirst();

        Boolean ciSuccess = null;
        String ciFailureReason = null;
        Long ciRunId = record.ciRunId();

        // 2. Check Release job verification
        Optional<Job> latestJobOpt = store.latestJob(tag, JobKind.RELEASE);
        Boolean jobSuccess = null;
        String jobFailureReason = null;

        if (latestJobOpt.isPresent()) {
            Job job = latestJobOpt.get();
            if (job.state() == JobState.SUCCEEDED) {
                jobSuccess = true;
            } else if (job.state() == JobState.FAILED || job.state() == JobState.LOST || job.state() == JobState.CANCELLED) {
                jobSuccess = false;
                jobFailureReason = job.failureReason().orElse("RELEASE_JOB_FAILED");
            }
        }

        if (releaseRunOpt.isPresent()) {
            WorkflowRun run = releaseRunOpt.get();
            ciRunId = run.runId();
            List<Event> reruns = releaseReruns(tag, run.runId());
            if ("completed".equalsIgnoreCase(run.status())) {
                if ("success".equalsIgnoreCase(run.conclusion().orElse(""))) {
                    ciSuccess = true;
                } else {
                    ciSuccess = false;
                    ciFailureReason = "CI_FAILED";
                }
            } else {
                // In progress: check timeout, counted from the start of the run or of its latest re-run
                Duration timeout = config.ci().timeout();
                Instant started = reruns.stream().map(Event::ts).max(Instant::compareTo)
                        .filter(rerunAt -> rerunAt.isAfter(run.createdAt())).orElse(run.createdAt());
                if (now.isAfter(started.plus(timeout))) {
                    ciSuccess = false;
                    ciFailureReason = "CI_TIMED_OUT";
                }
            }
        } else {
            // Not started: check start timeout
            Duration startTimeout = config.ci().startTimeout();
            if (latestJobOpt.isPresent()) {
                Instant startTime = latestJobOpt.get().createdAt();
                if (now.isAfter(startTime.plus(startTimeout))) {
                    ciSuccess = false;
                    ciFailureReason = "CI_NOT_STARTED";
                }
            }
        }

        // Update ci_run_id if newly observed
        if (ciRunId != null && !ciRunId.equals(record.ciRunId())) {
            ReleaseRecord updated = new ReleaseRecord(record.state(), releaseBranch, baseSha, ciRunId, record.tag(), record.reason());
            saveReleaseRecord(tag, updated);
        }

        // A failed CI run is not the end of the release yet: run its failed jobs again, a limited number of times
        if ("CI_FAILED".equals(ciFailureReason) && !Boolean.FALSE.equals(jobSuccess)
                && rerunFailedCiJobs(tag, baseSha, releaseRunOpt.get(), ctx)) {
            return;
        }

        // 3. Evaluate combined outcome
        if (Boolean.TRUE.equals(ciSuccess) && Boolean.TRUE.equals(jobSuccess)) {
            // SUCCESS -> Tag & Report
            performTagging(rel, record, baseSha, releaseBranch, ctx);
        } else if (Boolean.FALSE.equals(ciSuccess) || Boolean.FALSE.equals(jobSuccess)) {
            // FAILURE -> Record failure & Report
            String reason = ciFailureReason != null ? ciFailureReason : (jobFailureReason != null ? jobFailureReason : "VERIFICATION_FAILED");
            performFailure(rel, record, baseSha, reason, ctx);
        }
    }

    /** The {@code ci_retrigger} events that re-ran failed jobs of the CI run of a release, oldest last. */
    private List<Event> releaseReruns(String tag, long runId) {
        List<Event> reruns = new ArrayList<>();
        for (Event event : store.eventsOf(tag, 500)) {
            if (!EventTypes.CI_RETRIGGER.equals(event.type())) {
                continue;
            }
            try {
                if (JSON.readTree(event.detailJson().orElse("{}")).path("run_id").asLong() == runId) {
                    reruns.add(event);
                }
            } catch (JsonProcessingException ignored) {
                // an event without readable detail is not a re-run of this run
            }
        }
        return reruns;
    }

    /**
     * Runs the failed jobs of the release's CI run again instead of the whole run, at most
     * {@code limits.max-ci-retriggers} times per run. The branch is not touched.
     *
     * @return {@code true} if GitHub accepted the re-run, and the release keeps waiting for the run
     */
    private boolean rerunFailedCiJobs(String tag, String baseSha, WorkflowRun run, OpContext ctx) {
        int used = releaseReruns(tag, run.runId()).size();
        if (used >= config.limits().maxCiRetriggers()) {
            return false;
        }
        if (gateway.rerunFailedJobs(ctx, run.runId()) != RerunResult.ACCEPTED) {
            return false;
        }
        int count = used + 1;
        store.run(Durability.NORMAL, writer -> writer.appendEvent(NewEvent.of(EventTypes.CI_RETRIGGER)
                .bug(tag)
                .with("head_sha", baseSha)
                .with("run_id", run.runId())
                .with("count", count)
                .with("cause", "ci_failed")
                .with("method", "rerun_failed_jobs")));
        LOG.info("Re-ran the failed CI jobs of run " + run.runId() + " for release " + tag + " (" + count + ")");
        return true;
    }

    private void performTagging(ScheduledRelease rel, ReleaseRecord record, String baseSha, String releaseBranch, OpContext ctx) {
        String tag = rel.tag();

        // A tag on origin means that an earlier attempt got this far (3.4.4 rows 14 and 15)
        Optional<String> remote = gateway.remoteTag(tag);
        if (remote.isPresent()) {
            onRemoteTag(rel, record, remote.get(), ctx);
            return;
        }

        // The daemon never adds commits to the release branch: a tip other than base_sha means someone pushed to it.
        // The tag still goes on base_sha (which is on the branch), with an alert and a note in the tag message.
        Optional<String> driftedTip = gateway.remoteBranch(releaseBranch).filter(tip -> !tip.equals(baseSha));
        driftedTip.ifPresent(tip -> alertEngine.raiseAlert(
                ctx,
                "release_branch_drift",
                "Release branch " + releaseBranch + " tip " + tip + " differs from base SHA " + baseSha + "; tagging base SHA",
                "release_branch_drift:" + tag));

        // Determine previous release tag and backports included
        Optional<String> previousTag = findPreviousReleaseTag(rel);
        mirror.fetchOrigin();
        List<String> backports = collectMergedBackportsSince(previousTag, baseSha);

        String tagMessage = buildTagMessage(rel, baseSha, releaseBranch, previousTag, backports, VERIFICATION_SUMMARY);
        if (driftedTip.isPresent()) {
            tagMessage = tagMessage.replace("\n\nAssisted-by:",
                    "\nNote: release branch tip " + driftedTip.get() + " differs from base SHA " + baseSha
                            + "; tagged base SHA.\n\nAssisted-by:");
        }

        mirror.createAnnotatedTag(tag, baseSha, tagMessage);
        gateway.pushTag(ctx, tag);

        finishTagged(rel, record, previousTag, backports, ctx);
    }

    /** The tag exists on {@code origin} at {@code remoteSha}: at the base commit it finishes the release, elsewhere it is a conflict. */
    private void onRemoteTag(ScheduledRelease rel, ReleaseRecord record, String remoteSha, OpContext ctx) {
        String tag = rel.tag();
        if (remoteSha.equals(record.baseSha())) {
            Optional<String> previousTag = findPreviousReleaseTag(rel);
            mirror.fetchOrigin();
            finishTagged(rel, record, previousTag, collectMergedBackportsSince(previousTag, record.baseSha()), ctx);
            return;
        }
        saveReleaseRecord(tag, new ReleaseRecord(
                ReleaseState.TAG_CONFLICT, record.releaseBranch(), record.baseSha(), record.ciRunId(), tag, "tag_conflict"));
        // The alert rule of 12 reads the tag_conflict event
        store.run(Durability.NORMAL, writer -> writer.appendEvent(NewEvent.of(EventTypes.TAG_CONFLICT)
                .bug(tag)
                .with("tag", tag)
                .with("reason", "tag_conflict")));
    }

    private void finishTagged(
            ScheduledRelease rel, ReleaseRecord record, Optional<String> previousTag, List<String> backports, OpContext ctx) {
        String tag = rel.tag();
        String baseSha = record.baseSha();
        String verificationSummary = VERIFICATION_SUMMARY;

        // Open release report issue. It comes before the TAGGED record: a kill in between leaves the release verifying
        // with its tag on origin, which the next pass finishes (rows 13 to 15), while the other order never opens it.
        String issueTitle = Templates.releaseReportTitle(tag);
        String issueBody = Templates.releaseReportBody(tag, baseSha, previousTag, backports, verificationSummary);
        gateway.ensureIssueByTitle(ctx, issueTitle, issueBody, Set.of("jchaos/release"));

        ReleaseRecord taggedRecord = new ReleaseRecord(
                ReleaseState.TAGGED,
                record.releaseBranch(),
                baseSha,
                record.ciRunId(),
                tag,
                null
        );
        saveReleaseRecord(tag, taggedRecord);

        store.run(Durability.NORMAL, writer -> {
            writer.appendEvent(new NewEvent(
                    EventTypes.STATUS_CHANGED,
                    Optional.of(tag),
                    Optional.empty(),
                    Map.of("release", tag, "state", ReleaseState.TAGGED.name().toLowerCase(), "tag", tag)
            ));
            NewEvent tagged = NewEvent.of(EventTypes.RELEASE_TAGGED)
                    .bug(tag)
                    .with("tag", tag)
                    .with("base_sha", baseSha)
                    .with("branch", record.releaseBranch());
            writer.appendEvent(record.ciRunId() != null ? tagged.with("run_id", record.ciRunId()) : tagged);
        });

        LOG.info("Successfully verified and tagged release " + tag + " at " + baseSha);
    }

    private void performFailure(ScheduledRelease rel, ReleaseRecord record, String baseSha, String reason, OpContext ctx) {
        String tag = rel.tag();

        // The record comes last, for the reason given in finishTagged: until it is saved the next pass repeats the
        // alert and the issue, and both are deduplicated.
        alertEngine.raiseAlert(ctx, "release_verification_failed", "Release " + tag + " failed verification: " + reason, "release_failed:" + tag);

        String failureTitle = Templates.releaseFailureTitle(tag);
        String failureBody = Templates.releaseFailureBody(tag, baseSha, reason, "Verification failed with reason: " + reason);
        gateway.ensureIssueByTitle(ctx, failureTitle, failureBody, Set.of("jchaos/release-failure"));

        ReleaseRecord failedRecord = new ReleaseRecord(
                ReleaseState.VERIFICATION_FAILED,
                record.releaseBranch(),
                baseSha,
                record.ciRunId(),
                null,
                reason
        );
        saveReleaseRecord(tag, failedRecord);

        store.run(Durability.NORMAL, writer -> {
            writer.appendEvent(new NewEvent(
                    EventTypes.STATUS_CHANGED,
                    Optional.of(tag),
                    Optional.empty(),
                    Map.of("release", tag, "state", ReleaseState.VERIFICATION_FAILED.name().toLowerCase(), "reason", reason)
            ));
            writer.appendEvent(NewEvent.of(EventTypes.VERIFICATION_FAILED)
                    .bug(tag)
                    .with("tag", tag)
                    .with("branch", record.releaseBranch())
                    .with("reason", reason));
        });

        LOG.warn("Release verification failed for " + tag + " with reason: " + reason);
    }

    /**
     * Handles operator command `release-verify <tag> <branch>`.
     */
    public boolean handleReleaseVerifyCommand(String tag, String branch, StringBuilder errorOut) {
        Optional<ReleaseRecord> recordOpt = readReleaseRecord(tag);
        if (recordOpt.isEmpty() || recordOpt.get().state() != ReleaseState.VERIFICATION_FAILED) {
            errorOut.append("Release ").append(tag).append(" is not in verification_failed state");
            return false;
        }

        if (!branch.startsWith("release/" + tag + "-")) {
            errorOut.append("Branch ").append(branch).append(" does not start with release/").append(tag).append("-");
            return false;
        }

        Optional<String> branchHeadOpt = gateway.remoteBranch(branch);
        if (branchHeadOpt.isEmpty()) {
            errorOut.append("Branch ").append(branch).append(" not found on origin");
            return false;
        }

        String branchHeadSha = branchHeadOpt.get();
        String originBaseSha = mirror.resolve(mirror.originBase()).orElse("");
        if (originBaseSha.isBlank() || !mirror.isAncestor(branchHeadSha, originBaseSha)) {
            errorOut.append("Branch head ").append(branchHeadSha).append(" is not reachable from master");
            return false;
        }

        Schedule schedule = Schedule.of(config.release().schedule(), config.repo().tagPrefix().orElse(""), config.scan().since());
        Optional<ScheduledRelease> relOpt = schedule.entries().stream().filter(e -> e.tag().equals(tag)).findFirst();
        if (relOpt.isEmpty()) {
            errorOut.append("No schedule entry found for tag ").append(tag);
            return false;
        }
        ScheduledRelease rel = relOpt.get();

        Optional<String> versionContent = mirror.showFile(branchHeadSha, VersionNumbers.PATH);
        String expectedUpdate = VersionNumbers.extractUpdate(rel.version());
        String expectedDate = rel.date().toString();

        if (versionContent.isEmpty() || !VersionNumbers.matches(versionContent.get(), expectedUpdate, expectedDate)) {
            errorOut.append("Branch head does not match scheduled version ").append(rel.version()).append(" and date ").append(expectedDate);
            return false;
        }

        // Accept command: update release record to VERIFYING
        ReleaseRecord verifying = new ReleaseRecord(ReleaseState.VERIFYING, branch, branchHeadSha, null, null, null);
        saveReleaseRecord(tag, verifying);
        store.run(Durability.NORMAL, writer -> writer.appendEvent(NewEvent.of(EventTypes.RELEASE_VERIFIED)
                .bug(tag)
                .with("tag", tag)
                .with("branch", branch)
                .with("base_sha", branchHeadSha)));
        recordVerifying(tag, branch, branchHeadSha);

        // Queue new release job
        String jobId = new Ulid(clock).next();
        NewJob releaseJob = new NewJob(jobId, tag, JobKind.RELEASE, tag + branchHeadSha, 1);
        store.run(Durability.NORMAL, writer -> {
            if (writer.insertJob(releaseJob) == InsertJobResult.INSERTED) {
                writer.appendEvent(NewEvent.of(EventTypes.JOB_QUEUED)
                        .bug(tag)
                        .job(jobId)
                        .with("kind", JobKind.RELEASE.wire())
                        .with("attempt", 1)
                        .with("reason", "release_verify")
                        .with("base_sha", branchHeadSha));
            }
        });

        LOG.info("Accepted release-verify command for " + tag + " on branch " + branch);
        return true;
    }

    private void recordVerifying(String tag, String releaseBranch, String baseSha) {
        store.run(Durability.NORMAL, writer -> writer.appendEvent(NewEvent.of(EventTypes.RELEASE_VERIFYING)
                .bug(tag)
                .with("tag", tag)
                .with("base_sha", baseSha)
                .with("branch", releaseBranch)));
    }

    private Optional<String> findPreviousReleaseTag(ScheduledRelease current) {
        Schedule schedule = Schedule.of(config.release().schedule(), config.repo().tagPrefix().orElse(""), config.scan().since());
        List<ScheduledRelease> entries = schedule.entries();
        int idx = entries.indexOf(current);
        if (idx > 0) {
            ScheduledRelease prev = entries.get(idx - 1);
            Optional<ReleaseRecord> rec = readReleaseRecord(prev.tag());
            if (rec.isPresent() && rec.get().state() == ReleaseState.TAGGED) {
                return Optional.of(prev.tag());
            }
        }
        return Optional.empty();
    }

    /** The backports merged after the previous release's base commit, up to and including {@code currentBaseSha}. */
    private List<String> collectMergedBackportsSince(Optional<String> previousTag, String currentBaseSha) {
        Optional<String> previousBase = previousTag.flatMap(this::readReleaseRecord).map(ReleaseRecord::baseSha);
        List<Candidate> merged = store.candidatesByStatus(Set.of(CandidateStatus.MERGED));
        List<String> result = new ArrayList<>();
        for (Candidate c : merged) {
            if (c.mergeCommit().isEmpty()) {
                continue;
            }
            String mergeCommit = c.mergeCommit().get();
            if (!mirror.exists(mergeCommit)) {
                LOG.warn("Merge commit " + mergeCommit + " of " + c.bugId() + " is not in the mirror, left out of the release backports");
                continue;
            }
            if (!mirror.isAncestor(mergeCommit, currentBaseSha)) {
                continue;
            }
            if (previousBase.isPresent() && mirror.isAncestor(mergeCommit, previousBase.get())) {
                continue;
            }
            result.add(c.bugId() + ": " + c.title());
        }
        return result;
    }

    private String buildTagMessage(
            ScheduledRelease rel,
            String baseSha,
            String releaseBranch,
            Optional<String> previousTag,
            List<String> backports,
            String verificationSummary) {
        StringBuilder sb = new StringBuilder();
        sb.append("Release ").append(rel.tag()).append(" (").append(rel.version()).append(") scheduled for ").append(rel.date()).append("\n");
        sb.append("Branch: ").append(releaseBranch).append("\n");
        sb.append("Base SHA: ").append(baseSha).append("\n");
        previousTag.ifPresent(p -> sb.append("Previous release: ").append(p).append("\n"));
        sb.append("\nBackports (").append(backports.size()).append("):\n");
        int count = 0;
        for (String bp : backports) {
            if (count < 50) {
                sb.append("* ").append(bp).append("\n");
            }
            count++;
        }
        if (count > 50) {
            sb.append("... and ").append(count - 50).append(" more\n");
        }
        sb.append("\n").append(verificationSummary).append("\n\nAssisted-by: IBM Bob\n");
        return sb.toString();
    }

    public boolean isReleaseRecorded(String tag) {
        return store.syncState("release:" + tag).isPresent();
    }

    public Optional<ReleaseRecord> readReleaseRecord(String tag) {
        Optional<String> jsonOpt = store.syncState("release:" + tag);
        if (jsonOpt.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(JSON.readValue(jsonOpt.get(), ReleaseRecord.class));
        } catch (JsonProcessingException e) {
            LOG.error("Failed to parse release record for " + tag, e);
            return Optional.empty();
        }
    }

    public void saveReleaseRecord(String tag, ReleaseRecord record) {
        try {
            String json = JSON.writeValueAsString(record);
            store.run(Durability.NORMAL, writer -> {
                writer.putSyncState("release:" + tag, json);
            });
        } catch (JsonProcessingException e) {
            LOG.error("Failed to serialize release record for " + tag, e);
        }
    }
}
