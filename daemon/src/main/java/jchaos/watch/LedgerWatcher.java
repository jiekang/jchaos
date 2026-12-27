package jchaos.watch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.scheduler.Scheduled;
import io.quarkus.scheduler.Scheduled.ConcurrentExecution;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import jchaos.config.JchaosConfig;
import jchaos.config.Mode;
import jchaos.gate.CiRerun;
import jchaos.github.Conditional;
import jchaos.github.GitHubAuthException;
import jchaos.github.GitHubGateway;
import jchaos.github.GitHubUnavailableException;
import jchaos.github.IssueSnapshot;
import jchaos.github.Labels;
import jchaos.github.Markers;
import jchaos.github.OpContext;
import jchaos.github.PullSnapshot;
import jchaos.github.RateLimitedException;
import jchaos.github.ReviewSnapshot;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.TriageVerdict;
import jchaos.model.Ulid;
import jchaos.publish.LabelMirror;
import jchaos.publish.PublicationLoop;
import jchaos.result.JobContract;
import jchaos.result.JobResult;
import jchaos.result.Outcome;
import jchaos.store.Candidate;
import jchaos.store.CandidatePatch;
import jchaos.store.CandidatePrerequisite;
import jchaos.store.CiAssessJob;
import jchaos.store.CiRun;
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
import jchaos.store.SyncKeys;
import org.jboss.logging.Logger;

/**
 * LedgerWatcher (architecture 4.4).
 * Periodically runs the watch loop to:
 * 1. Read watermarks, conditional issues, and PRs via GitHubGateway conditional HTTP requests.
 * 2. Enforce system label protection on backport issues.
 * 3. Track and evaluate control issue pause labels.
 * 4. Scan candidates and ensure triage jobs (T1) are queued for discovered candidates.
 * 5. Handle completed triage results and transition candidates to staged or excluded.
 * 6. Record {@code last_watch_ok} once every step has completed; {@code last_heartbeat_at} is written at the start
 *    of each cycle, so a cycle that fails shows a live daemon but a stale {@code last_watch_ok}.
 */
@ApplicationScoped
public class LedgerWatcher {

    private static final Logger LOG = Logger.getLogger(LedgerWatcher.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final StateStore store;
    private final GitHubGateway gateway;
    private final JchaosConfig config;
    private final Clock clock;
    private final jchaos.watch.prereq.PrerequisiteService prereqService;
    private final jchaos.gate.CiTracker ciTracker;
    private final jchaos.pr.ResultProcessor resultProcessor;
    private final jchaos.gate.train.MergeTrain mergeTrain;
    private final jchaos.pr.Janitor janitor;
    private final jchaos.git.MirrorManager mirror;
    private final jchaos.release.bump.VersionBumpService versionBumpService;
    private final jchaos.release.ReleaseOrchestrator releaseOrchestrator;
    private final CiEvidenceService ciEvidence;
    private final jchaos.gate.MergeGate mergeGate;

    private final Map<Integer, IssueSnapshot> issueCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Integer, PullSnapshot> openPullsCache = new java.util.concurrent.ConcurrentHashMap<>();

    @Inject
    public LedgerWatcher(
            StateStore store,
            GitHubGateway gateway,
            JchaosConfig config,
            Clock clock,
            jchaos.watch.prereq.PrerequisiteService prereqService,
            jchaos.gate.CiTracker ciTracker,
            jchaos.pr.ResultProcessor resultProcessor,
            jchaos.gate.train.MergeTrain mergeTrain,
            jchaos.pr.Janitor janitor,
            jchaos.git.MirrorManager mirror,
            jchaos.release.bump.VersionBumpService versionBumpService,
            jchaos.release.ReleaseOrchestrator releaseOrchestrator,
            CiEvidenceService ciEvidence,
            jchaos.gate.MergeGate mergeGate) {
        this.store = store;
        this.gateway = gateway;
        this.config = config;
        this.clock = clock;
        this.prereqService = prereqService;
        this.ciTracker = ciTracker;
        this.resultProcessor = resultProcessor;
        this.mergeTrain = mergeTrain;
        this.janitor = janitor;
        this.mirror = mirror;
        this.versionBumpService = versionBumpService;
        this.releaseOrchestrator = releaseOrchestrator;
        this.ciEvidence = ciEvidence;
        this.mergeGate = mergeGate != null ? mergeGate : (mirror != null ? new jchaos.gate.MergeGate(store, mirror) : null);
    }

    public LedgerWatcher(
            StateStore store,
            GitHubGateway gateway,
            JchaosConfig config,
            Clock clock,
            jchaos.watch.prereq.PrerequisiteService prereqService,
            jchaos.gate.CiTracker ciTracker,
            jchaos.pr.ResultProcessor resultProcessor,
            jchaos.gate.train.MergeTrain mergeTrain,
            jchaos.pr.Janitor janitor,
            jchaos.git.MirrorManager mirror,
            jchaos.release.bump.VersionBumpService versionBumpService,
            jchaos.release.ReleaseOrchestrator releaseOrchestrator,
            CiEvidenceService ciEvidence) {
        this(store, gateway, config, clock, prereqService, ciTracker, resultProcessor, mergeTrain, janitor, mirror,
                versionBumpService, releaseOrchestrator, ciEvidence, null);
    }

    public LedgerWatcher(
            StateStore store,
            GitHubGateway gateway,
            JchaosConfig config,
            Clock clock,
            jchaos.watch.prereq.PrerequisiteService prereqService,
            jchaos.gate.CiTracker ciTracker,
            jchaos.pr.ResultProcessor resultProcessor,
            jchaos.gate.train.MergeTrain mergeTrain,
            jchaos.pr.Janitor janitor,
            jchaos.git.MirrorManager mirror,
            jchaos.release.bump.VersionBumpService versionBumpService,
            jchaos.release.ReleaseOrchestrator releaseOrchestrator) {
        this(store, gateway, config, clock, prereqService, ciTracker, resultProcessor, mergeTrain, janitor, mirror,
                versionBumpService, releaseOrchestrator, null);
    }

    public LedgerWatcher(
            StateStore store,
            GitHubGateway gateway,
            JchaosConfig config,
            Clock clock,
            jchaos.watch.prereq.PrerequisiteService prereqService) {
        this(store, gateway, config, clock, prereqService, null, null, null, null, null, null, null, null);
    }

    public LedgerWatcher(StateStore store, GitHubGateway gateway, JchaosConfig config, Clock clock) {
        this(
                store,
                gateway,
                config,
                clock,
                new jchaos.watch.prereq.PrerequisiteService(
                        new jchaos.git.GitMirrorManager(
                                config.home(),
                                config.repo().baseBranch(),
                                new jchaos.git.GitMirrorManager.Remote("https://github.com/" + config.repo().slug() + ".git", jchaos.git.GitCommand.Protocol.HTTPS),
                                new jchaos.git.GitMirrorManager.Remote("https://github.com/openjdk/jdk.git", jchaos.git.GitCommand.Protocol.HTTPS),
                                Optional::empty,
                                new jchaos.git.DefaultProcessRunner(clock),
                                new jchaos.git.MirrorLock(),
                                clock),
                        config));
    }

    @Scheduled(every = "{jchaos.watch.interval}", concurrentExecution = ConcurrentExecution.SKIP)
    void scheduledTick() {
        tick();
    }

    /** One pass of the watch cycle. */
    public synchronized void tick() {
        try {
            Instant now = clock.instant();
            String nowStr = now.toString();
            LOG.debugf("watcher: cycle started (%s mode)", config.mode().wire());

            // Liveness: last_heartbeat_at is written on every cycle. last_watch_ok is written only at the end of a
            // cycle that completed, so a failing cycle (a bad token, GitHub down) leaves it stale for doctor and alerts.
            store.run(Durability.NORMAL, writer -> writer.putSyncState("last_heartbeat_at", nowStr));

            // 1. Check control issue pause/resume via jchaos-paused label
            LOG.debugf("watcher: checking the control issue");
            checkControlIssue();

            // 2. Process conditional issues & system label protection. The issue cursor (ETag and watermark) is only
            // held here and committed with last_watch_ok at the end: a cycle that fails partway re-reads the issues.
            LOG.debugf("watcher: polling the backport issues");
            IssueCursor issueCursor = processIssues(now);

            // 3. Process conditional pulls
            LOG.debugf("watcher: polling the open backport pull requests");
            processPulls();

            // 4. Process candidate triage jobs & triage completed results
            LOG.debugf("watcher: processing the triage of discovered candidates");
            processTriageResults();

            // 5. In production mode, promote staged candidates and run production pipeline
            if (config.mode() == Mode.PRODUCTION) {
                LOG.debugf("watcher: running the production pipeline");
                promoteStagedCandidates();
                processQueuedCandidates();
                if (resultProcessor != null) {
                    resultProcessor.processCompletedJobs();
                }
                if (versionBumpService != null) {
                    versionBumpService.processVersionBump();
                }
                if (releaseOrchestrator != null) {
                    releaseOrchestrator.processReleases();
                }

                Map<String, String> branchSnapshot = new java.util.HashMap<>(gateway.remoteBranches(jchaos.github.RefAllowlist.BACKPORT_PREFIX));
                Map<Integer, PullSnapshot> pullSnapshot = new java.util.HashMap<>(openPullsCache);

                pollCiForOpenPrs(branchSnapshot, pullSnapshot);
                evaluateCiTimeouts(now, branchSnapshot, pullSnapshot);
                if (mergeTrain != null) {
                    mergeTrain.advanceTrain(branchSnapshot);
                }
                if (janitor != null) {
                    janitor.runJanitorPass();
                }
                if (ciEvidence != null) {
                    ciEvidence.cleanup();
                }
            }

            store.run(Durability.NORMAL, writer -> {
                issueCursor.etag().ifPresent(etag -> writer.putSyncState(SyncKeys.ISSUES_ETAG, etag));
                writer.putSyncState(SyncKeys.ISSUES_WATERMARK, issueCursor.watermark().toString());
                writer.putSyncState(SyncKeys.LAST_WATCH_OK, nowStr);
            });
            LOG.debugf("watcher: cycle completed");

        } catch (GitHubAuthException e) {
            // A credential problem repeats every cycle until the token is fixed: one line, no stack trace.
            LOG.errorf("watcher cycle failed: %s", e.getMessage());
        } catch (RateLimitedException e) {
            LOG.warnf("watcher cycle skipped: %s", e.getMessage());
        } catch (GitHubUnavailableException e) {
            LOG.warnf("watcher cycle failed, GitHub unavailable: %s", e.getMessage());
        } catch (Exception e) {
            LOG.errorf(e, "watcher cycle failed (%s): %s", e.getClass().getSimpleName(), e.getMessage());
        }
    }

    private void checkControlIssue() {
        Optional<String> controlIssueStr = store.syncState(SyncKeys.CONTROL_ISSUE);
        Optional<IssueSnapshot> controlIssueOpt = Optional.empty();
        if (controlIssueStr.isPresent()) {
            try {
                int number = Integer.parseInt(controlIssueStr.get());
                controlIssueOpt = gateway.issue(number);
            } catch (NumberFormatException e) {
                // ignore
            }
        }
        if (controlIssueOpt.isEmpty()) {
            controlIssueOpt = gateway.findIssueByTitle("[jchaos] Control");
            if (controlIssueOpt.isPresent()) {
                int num = controlIssueOpt.get().number();
                store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.CONTROL_ISSUE, String.valueOf(num)));
            }
        }

        if (controlIssueOpt.isPresent()) {
            IssueSnapshot controlIssue = controlIssueOpt.get();
            boolean hasPauseLabel = controlIssue.labels().contains(Labels.JCHAOS_PAUSED);
            boolean labelSeen = store.syncState(SyncKeys.CONTROL_LABEL_PAUSED).filter("true"::equals).isPresent();
            boolean currentlyPaused = store.syncState(SyncKeys.DISPATCH_PAUSED).filter("true"::equals).isPresent();

            LOG.debugf("watcher: control issue #%d, pause label %s (seen %s), dispatch paused %s",
                    controlIssue.number(), hasPauseLabel, labelSeen, currentlyPaused);
            if (hasPauseLabel != labelSeen) {
                // The label changed since the last cycle: a human did it, and the label is authoritative.
                store.run(Durability.NORMAL, writer -> {
                    writer.putSyncState(SyncKeys.CONTROL_LABEL_PAUSED, String.valueOf(hasPauseLabel));
                    if (hasPauseLabel != currentlyPaused) {
                        writer.putSyncState(SyncKeys.DISPATCH_PAUSED, String.valueOf(hasPauseLabel));
                        writer.appendEvent(new NewEvent(
                                hasPauseLabel ? EventTypes.PAUSED : EventTypes.RESUMED,
                                Optional.empty(),
                                Optional.empty(),
                                Map.of("source", "label")
                        ));
                    }
                });
            } else if (hasPauseLabel != currentlyPaused) {
                // The label is as the watcher saw it, so the operator command changed the dispatch state:
                // show it on the control issue instead of undoing it.
                gateway.setControlPaused(OpContext.none(), controlIssue.number(), currentlyPaused);
                store.run(Durability.NORMAL, writer ->
                        writer.putSyncState(SyncKeys.CONTROL_LABEL_PAUSED, String.valueOf(currentlyPaused)));
            }
        }
    }

    /** Issue-sync position to persist once the whole cycle has completed. */
    private record IssueCursor(Optional<String> etag, Instant watermark) {}

    private IssueCursor processIssues(Instant now) {
        Optional<String> watermarkStr = store.syncState(SyncKeys.ISSUES_WATERMARK);
        Optional<String> issuesEtag = store.syncState(SyncKeys.ISSUES_ETAG);
        Optional<Instant> since = watermarkStr.map(Instant::parse);

        Conditional<List<IssueSnapshot>> issuesConditional = gateway.backportIssues(since, issuesEtag);

        if (issuesConditional.modified()) {
            List<IssueSnapshot> issues = issuesConditional.value().get();
            LOG.debugf("watcher: %d backport issue(s) changed since %s", issues.size(), since.map(Instant::toString).orElse("the beginning"));
            for (IssueSnapshot issue : issues) {
                issueCache.put(issue.number(), issue);
                processSingleIssue(issue);
            }
        } else {
            LOG.debugf("watcher: the backport issues are unchanged (not modified)");
        }

        // The new watermark has a 2-minute safety overlap.
        return new IssueCursor(issuesConditional.etag(), now.minusSeconds(120));
    }

    private void processSingleIssue(IssueSnapshot issue) {
        if (!issue.labels().contains(Labels.BACKPORT)) {
            return;
        }

        Optional<Candidate> candidateOpt = store.candidateByIssue(issue.number());
        if (candidateOpt.isEmpty()) {
            Optional<Markers.Marker> markerOpt = issue.marker();
            if (markerOpt.isPresent() && markerOpt.get() instanceof Markers.BackportMarker backportMarker) {
                candidateOpt = store.candidate(backportMarker.bugId());
            }
        }

        if (candidateOpt.isEmpty()) {
            return;
        }

        Candidate candidate = candidateOpt.get();

        // The Publication Loop has a change of this candidate to publish and sets the labels itself: the issue still
        // shows the previous status, which is not a human edit.
        if (PublicationLoop.publicationPending(store, candidate)) {
            return;
        }

        Set<String> expectedSystemLabels = new HashSet<>();
        expectedSystemLabels.add(Labels.BACKPORT);
        expectedSystemLabels.add(candidate.status().label());
        if (candidate.security()) {
            expectedSystemLabels.add(Labels.CPU_SECURITY);
        }

        Set<String> actualSystemLabels = new HashSet<>();
        for (String label : issue.labels()) {
            if (Labels.isSystemOwned(label)) {
                actualSystemLabels.add(label);
            }
        }

        if (!actualSystemLabels.equals(expectedSystemLabels)) {
            LOG.debugf("watcher: issue #%d of %s has system labels %s, expected %s: reverting",
                    issue.number(), candidate.bugId(), actualSystemLabels, expectedSystemLabels);
            OpContext opContext = OpContext.bug(candidate.bugId());
            gateway.setIssueLabels(opContext, issue.number(), expectedSystemLabels);

            Set<String> mismatched = new HashSet<>(actualSystemLabels);
            mismatched.addAll(expectedSystemLabels);
            Set<String> intersection = new HashSet<>(actualSystemLabels);
            intersection.retainAll(expectedSystemLabels);
            mismatched.removeAll(intersection);

            store.run(Durability.NORMAL, writer -> {
                for (String label : mismatched) {
                    writer.appendEvent(new NewEvent(
                            EventTypes.LABEL_REVERTED,
                            Optional.of(candidate.bugId()),
                            Optional.empty(),
                            Map.of("label", label)
                    ));
                }
            });
        }
    }

    private void processPulls() {
        Optional<String> prsEtag = store.syncState(SyncKeys.PRS_ETAG);
        Conditional<List<PullSnapshot>> prsConditional = gateway.openBackportPulls(prsEtag);

        if (prsConditional.etag().isPresent()) {
            store.run(Durability.NORMAL, writer -> {
                writer.putSyncState(SyncKeys.PRS_ETAG, prsConditional.etag().get());
            });
        }

        if (prsConditional.modified()) {
            List<PullSnapshot> pulls = prsConditional.value().orElse(List.of());
            LOG.debugf("watcher: %d open backport pull request(s)", pulls.size());
            openPullsCache.clear();
            for (PullSnapshot pull : pulls) {
                openPullsCache.put(pull.number(), pull);
                reconcileReviewsForPull(pull);
            }
        } else {
            LOG.debugf("watcher: the open backport pull requests are unchanged (not modified)");
        }

        if (config.mode() == Mode.STAGE) {
            // Stage mode skips all PR-related triggers.
            return;
        }
    }

    private Optional<String> resolveOriginBase() {
        if (mirror == null) {
            return Optional.empty();
        }
        try {
            return mirror.resolve(mirror.originBase());
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private void reconcileReviewsForPull(PullSnapshot pull) {
        String seenKey = "pr_seen:" + pull.number();
        String currentSignature = pull.headSha() + ":" + pull.updatedAt();
        Optional<String> previousSignature = store.syncState(seenKey);
        if (previousSignature.isPresent() && previousSignature.get().equals(currentSignature)) {
            return;
        }

        List<ReviewSnapshot> reviews = gateway.reviews(pull.number());
        store.run(Durability.NORMAL, writer -> writer.putSyncState(seenKey, currentSignature));

        if (resultProcessor == null) {
            return;
        }

        Optional<Candidate> candidateOpt = store.candidateByPr(pull.number());
        if (candidateOpt.isEmpty()) {
            Optional<Markers.Marker> markerOpt = pull.marker();
            if (markerOpt.isPresent() && markerOpt.get() instanceof Markers.BackportMarker backportMarker) {
                candidateOpt = store.candidate(backportMarker.bugId());
            }
        }
        if (candidateOpt.isEmpty()) {
            return;
        }

        Candidate candidate = candidateOpt.get();
        Optional<Job> latest = store.latestJob(candidate.bugId(), JobKind.REVIEW)
                .filter(job -> job.state() == JobState.SUCCEEDED);
        if (latest.isEmpty()) {
            return;
        }
        String head = latest.flatMap(job -> {
            try {
                return job.resultJson().map(JobContract::parseResult);
            } catch (RuntimeException e) {
                return Optional.empty();
            }
        }).flatMap(JobResult::headSha).orElse(pull.headSha());

        String jobId = latest.get().jobId();
        boolean alreadyRecorded = store.eventsOf(candidate.bugId(), 500).stream()
                .anyMatch(e -> EventTypes.REVIEW_POSTED.equals(e.type()) && e.jobId().filter(jobId::equals).isPresent());
        if (alreadyRecorded) {
            return;
        }

        String login = gateway.authenticatedLogin();
        boolean posted = reviews.stream()
                .anyMatch(review -> review.commitSha().equals(head) && review.authorLogin().equals(login));
        if (posted) {
            resultProcessor.recordReviewPosted(candidate.bugId(), jobId, pull.number(), head);
        }
    }

    private void processTriageResults() {
        List<Candidate> discovered = store.candidatesByStatus(Set.of(CandidateStatus.DISCOVERED));
        LOG.debugf("watcher: %d discovered candidate(s) awaiting triage", discovered.size());

        for (Candidate candidate : discovered) {
            ensureTriageJob(candidate);
            checkTriageCompletion(candidate);
        }
    }

    private void ensureTriageJob(Candidate candidate) {
        String triggerFingerprint = candidate.bugId() + candidate.upstreamCommit();
        String jobId = new Ulid(clock).next();
        NewJob triageJob = new NewJob(jobId, candidate.bugId(), JobKind.TRIAGE, triggerFingerprint);

        store.run(Durability.NORMAL, writer -> {
            InsertJobResult jobResult = writer.insertJob(triageJob);
            if (jobResult == InsertJobResult.INSERTED) {
                writer.appendEvent(new NewEvent(
                        EventTypes.JOB_QUEUED,
                        Optional.of(candidate.bugId()),
                        Optional.of(jobId),
                        Map.of("kind", JobKind.TRIAGE.wire(), "attempt", 1)
                ));
            }
        });
    }

    private void checkTriageCompletion(Candidate candidate) {
        Optional<Job> latestTriageJobOpt = store.latestJob(candidate.bugId(), JobKind.TRIAGE);
        if (latestTriageJobOpt.isPresent()) {
            Job triageJob = latestTriageJobOpt.get();
            if (triageJob.state() == JobState.SUCCEEDED) {
                String resultJson = triageJob.resultJson().orElseThrow(() ->
                        new IllegalStateException("Job SUCCEEDED but resultJson is missing"));
                JobResult result = JobContract.parseResult(resultJson);

                boolean isSecurity = result.security().orElse(false);
                LOG.debugf("watcher: triage of %s finished with outcome %s (security %s)",
                        candidate.bugId(), result.outcome(), isSecurity);

                if (result.outcome() == Outcome.ACCEPT) {
                    store.run(Durability.NORMAL, writer -> {
                        var resolution = prereqService.resolvePrerequisites(
                                writer,
                                candidate.bugId(),
                                result.prerequisites(),
                                isSecurity);

                        CandidateStatus nextStatus;
                        String reason;
                        CandidatePatch patch = CandidatePatch.create()
                                .setTriage(TriageVerdict.ACCEPT, result.summary())
                                .setSecurity(isSecurity);

                        if (resolution.status() == jchaos.watch.prereq.PrerequisiteResolution.Status.UNRESOLVED ||
                                resolution.status() == jchaos.watch.prereq.PrerequisiteResolution.Status.CYCLE ||
                                resolution.status() == jchaos.watch.prereq.PrerequisiteResolution.Status.DEPTH) {
                            nextStatus = CandidateStatus.FAILED;
                            reason = resolution.failureReason().orElse("prerequisite_error");
                            patch.setStatus(nextStatus).setFailureReason(reason);
                        } else if (config.mode() == Mode.STAGE) {
                            nextStatus = CandidateStatus.STAGED;
                            reason = "triage_accepted_stage_mode";
                            patch.setStatus(nextStatus);
                        } else if (resolution.status() == jchaos.watch.prereq.PrerequisiteResolution.Status.BLOCKED) {
                            nextStatus = CandidateStatus.BLOCKED;
                            reason = "triage_accepted_blocked_on_prerequisites";
                            patch.setStatus(nextStatus);
                        } else {
                            nextStatus = CandidateStatus.QUEUED;
                            reason = "triage_accepted";
                            patch.setStatus(nextStatus);
                        }

                        boolean updated = writer.updateCandidate(candidate.bugId(), Optional.of(CandidateStatus.DISCOVERED), patch);
                        if (updated) {
                            writer.appendEvent(new NewEvent(
                                    EventTypes.STATUS_CHANGED,
                                    Optional.of(candidate.bugId()),
                                    Optional.empty(),
                                    Map.of("from", CandidateStatus.DISCOVERED.wire(),
                                           "to", nextStatus.wire(),
                                           "reason", reason)
                            ));

                            writer.appendEvent(new NewEvent(
                                    EventTypes.TRIAGE_VERDICT,
                                    Optional.of(candidate.bugId()),
                                    Optional.empty(),
                                    Map.of("outcome", TriageVerdict.ACCEPT.wire(),
                                           "security", isSecurity)
                            ));
                        }
                    });
                } else if (result.outcome() == Outcome.EXCLUDE) {
                    store.run(Durability.NORMAL, writer -> {
                        CandidatePatch patch = CandidatePatch.create()
                                .setTriage(TriageVerdict.EXCLUDE, result.summary())
                                .setSecurity(isSecurity)
                                .setStatus(CandidateStatus.EXCLUDED);

                        boolean updated = writer.updateCandidate(candidate.bugId(), Optional.of(CandidateStatus.DISCOVERED), patch);
                        if (updated) {
                            writer.appendEvent(new NewEvent(
                                    EventTypes.STATUS_CHANGED,
                                    Optional.of(candidate.bugId()),
                                    Optional.empty(),
                                    Map.of("from", CandidateStatus.DISCOVERED.wire(),
                                           "to", CandidateStatus.EXCLUDED.wire(),
                                           "reason", "triage_excluded")
                            ));

                            writer.appendEvent(new NewEvent(
                                    EventTypes.TRIAGE_VERDICT,
                                    Optional.of(candidate.bugId()),
                                    Optional.empty(),
                                    Map.of("outcome", TriageVerdict.EXCLUDE.wire(),
                                           "security", isSecurity)
                            ));
                        }
                    });
                }
            }
        }
    }

    private void promoteStagedCandidates() {
        List<Candidate> staged = store.candidatesByStatus(Set.of(CandidateStatus.STAGED));
        for (Candidate candidate : staged) {
            List<CandidatePrerequisite> prereqs = store.prerequisitesOf(candidate.bugId());
            boolean hasUnmerged = false;
            if (!prereqs.isEmpty()) {
                hasUnmerged = prereqs.stream().anyMatch(p -> {
                    Optional<Candidate> c = store.candidate(p.prerequisiteBugId());
                    return c.isEmpty() || c.get().status() != CandidateStatus.MERGED;
                });
            }

            CandidateStatus target = StateMachine.onPromotionFromStaged(hasUnmerged);
            LOG.debugf("watcher: promoting staged candidate %s to %s (unmerged prerequisites: %s)",
                    candidate.bugId(), target.wire(), hasUnmerged);
            store.run(Durability.NORMAL, writer -> {
                boolean updated = writer.updateCandidate(
                        candidate.bugId(),
                        Optional.of(CandidateStatus.STAGED),
                        CandidatePatch.status(target));
                if (updated) {
                    writer.appendEvent(new NewEvent(
                            EventTypes.STATUS_CHANGED,
                            Optional.of(candidate.bugId()),
                            Optional.empty(),
                            Map.of("from", CandidateStatus.STAGED.wire(),
                                   "to", target.wire(),
                                   "reason", "staged_promoted_to_production")
                    ));
                }
            });
        }
    }

    private void processQueuedCandidates() {
        List<Candidate> queued = store.candidatesByStatus(Set.of(CandidateStatus.QUEUED));
        LOG.debugf("watcher: %d queued candidate(s) to evaluate for an author job", queued.size());
        for (Candidate candidate : queued) {
            List<CandidatePrerequisite> prereqs = store.prerequisitesOf(candidate.bugId());
            Optional<Job> latestAuthor = store.latestJob(candidate.bugId(), JobKind.AUTHOR);
            int attempt = latestAuthor.map(j -> j.attempt() + 1).orElse(1);
            String jobId = new Ulid(clock).next();

            Optional<NewJob> authorJobOpt = jchaos.watch.triggers.T2AuthorTrigger.evaluate(
                    jobId,
                    candidate,
                    prereqs,
                    store::candidate,
                    attempt);

            if (authorJobOpt.isEmpty()) {
                LOG.debugf("watcher: no author job for %s yet", candidate.bugId());
            }
            if (authorJobOpt.isPresent()) {
                NewJob authorJob = authorJobOpt.get();
                LOG.debugf("watcher: queueing author job %s for %s, attempt %d", jobId, candidate.bugId(), attempt);
                store.run(Durability.NORMAL, writer -> {
                    InsertJobResult result = writer.insertJob(authorJob);
                    if (result == InsertJobResult.INSERTED) {
                        writer.updateCandidate(candidate.bugId(), Optional.of(CandidateStatus.QUEUED), CandidatePatch.status(CandidateStatus.AUTHORING));
                        writer.appendEvent(new NewEvent(
                                EventTypes.JOB_QUEUED,
                                Optional.of(candidate.bugId()),
                                Optional.of(jobId),
                                Map.of("kind", JobKind.AUTHOR.wire(), "attempt", attempt)
                        ));
                        writer.appendEvent(new NewEvent(
                                EventTypes.STATUS_CHANGED,
                                Optional.of(candidate.bugId()),
                                Optional.of(jobId),
                                Map.of("from", CandidateStatus.QUEUED.wire(),
                                       "to", CandidateStatus.AUTHORING.wire(),
                                       "reason", "author_job_queued")
                        ));
                    }
                });
            }
        }
    }

    /**
     * Whether the newest {@code ci-assess} job of the candidate has succeeded for this head and the waiver decision
     * (granted or refused) is not recorded yet: the job finished after this cycle's results were processed.
     */
    private boolean assessmentUndecided(Candidate candidate, String headSha) {
        Optional<Job> finished = store.latestJob(candidate.bugId(), JobKind.CI_ASSESS)
                .filter(job -> job.state() == JobState.SUCCEEDED)
                .filter(job -> CiAssessJob.targetOf(job).map(t -> t.headSha().equals(headSha)).orElse(false));
        return finished.isPresent()
                && store.eventsOf(candidate.bugId(), 500).stream()
                        .noneMatch(e -> (EventTypes.CI_WAIVER_GRANTED.equals(e.type())
                                        || EventTypes.CI_WAIVER_REFUSED.equals(e.type()))
                                && e.jobId().filter(finished.get().jobId()::equals).isPresent());
    }

    private Optional<IssueSnapshot> resolveIssue(int number) {
        IssueSnapshot cached = issueCache.get(number);
        if (cached != null) {
            return Optional.of(cached);
        }
        Optional<IssueSnapshot> fetched = gateway.issue(number);
        fetched.ifPresent(issue -> issueCache.put(number, issue));
        return fetched;
    }

    private Optional<PullSnapshot> resolvePull(int prNumber, Map<Integer, PullSnapshot> pullSnapshot) {
        if (pullSnapshot != null && pullSnapshot.containsKey(prNumber)) {
            return Optional.ofNullable(pullSnapshot.get(prNumber));
        }
        Optional<PullSnapshot> fetched = gateway.pull(prNumber);
        if (pullSnapshot != null) {
            fetched.ifPresent(snap -> pullSnapshot.put(prNumber, snap));
        }
        return fetched;
    }

    private Optional<String> resolveBranchHead(String branch, Map<String, String> branchSnapshot) {
        if (branchSnapshot != null && branchSnapshot.containsKey(branch)) {
            return Optional.ofNullable(branchSnapshot.get(branch));
        }
        Optional<String> fetched = gateway.remoteBranch(branch);
        if (branchSnapshot != null) {
            fetched.ifPresent(sha -> branchSnapshot.put(branch, sha));
        }
        return fetched;
    }

    private void pollCiForOpenPrs(Map<String, String> branchSnapshot, Map<Integer, PullSnapshot> pullSnapshot) {
        if (ciTracker == null) {
            return;
        }

        // Poll CI for active candidate PRs
        List<Candidate> open = store.candidatesByStatus(Set.of(
                CandidateStatus.PR_OPEN,
                CandidateStatus.REVIEWING,
                CandidateStatus.FIXING));
        LOG.debugf("watcher: polling CI for %d open candidate PR(s)", open.size());

        for (Candidate candidate : open) {
            if (candidate.prNumber().isPresent() && candidate.branch().isPresent()) {
                int prNumber = candidate.prNumber().getAsInt();
                String branch = candidate.branch().get();
                Optional<String> remoteHead = resolveBranchHead(branch, branchSnapshot);
                remoteHead.ifPresent(headSha -> {
                    Optional<CiRun> existing = store.ciRun(prNumber, headSha);
                    if (existing.isEmpty() || !"completed".equalsIgnoreCase(existing.get().status().orElse(""))) {
                        String baseSha = resolveOriginBase().orElse(null);
                        ciTracker.pollCi(prNumber, headSha, Optional.ofNullable(baseSha));
                    }
                    Optional<CiRun> ciRunOpt = store.ciRun(prNumber, headSha);

                    // Reconcile PR labels if remote pull exists
                    resolvePull(prNumber, pullSnapshot).ifPresent(pull -> {
                        boolean approved = mergeGate != null && mergeGate.evaluateG1(candidate, headSha);
                        boolean waived = ciRunOpt.isPresent() && ciRunOpt.get().waiverJobId().isPresent();
                        boolean security = candidate.security();
                        Set<String> expected = LabelMirror.pullLabelsFor(approved, waived, security);
                        Set<String> actual = pull.labels().stream().filter(Labels::isSystemOwned).collect(Collectors.toSet());
                        if (!actual.equals(expected)) {
                            gateway.setPullLabels(OpContext.bug(candidate.bugId()), prNumber, expected);
                            pullSnapshot.remove(prNumber);
                        }
                    });

                    // Cancel stale QUEUED ci-assess jobs if head moved or run changed
                    Optional<Job> activeAssess = store.activeJob(candidate.bugId(), JobKind.CI_ASSESS);
                    if (activeAssess.isPresent()) {
                        Job assessJob = activeAssess.get();
                        if (assessJob.state() == JobState.QUEUED) {
                            Optional<CiAssessJob.Target> targetOpt = CiAssessJob.targetOf(assessJob);
                            boolean isStale = targetOpt.isEmpty()
                                    || targetOpt.get().prNumber() != prNumber
                                    || !targetOpt.get().headSha().equals(headSha)
                                    || ciRunOpt.isEmpty()
                                    || ciRunOpt.get().runId().isEmpty()
                                    || ciRunOpt.get().runId().getAsLong() != targetOpt.get().runId();
                            if (isStale) {
                                store.run(Durability.NORMAL, writer -> {
                                    JobPatch patch = JobPatch.to(JobState.CANCELLED)
                                            .setFinishedAt(clock.instant())
                                            .setFailureReason("stale target")
                                            .clearContainerId()
                                            .clearLeaseUntil()
                                            .clearNotBefore();
                                    if (writer.transitionJob(assessJob.jobId(), JobState.QUEUED, patch)) {
                                        writer.appendEvent(NewEvent.of(EventTypes.JOB_CANCELLED)
                                                .bug(candidate.bugId())
                                                .job(assessJob.jobId())
                                                .with("kind", JobKind.CI_ASSESS.wire())
                                                .with("attempt", assessJob.attempt())
                                                .with("reason", "stale target"));
                                    }
                                });
                                activeAssess = Optional.empty();
                            }
                        }
                    }

                    // T15: evaluate CI assessment trigger
                    boolean g1Holds = mergeGate != null && mergeGate.evaluateG1(candidate, headSha);
                    int assessCount = store.countJobs(candidate.bugId(), JobKind.CI_ASSESS);
                    int maxAssessments = config.limits().maxCiAssessments();
                    boolean waiverEnabled = config.ci().waiver().enabled();
                    String assessJobId = new Ulid(clock).next();

                    jchaos.watch.triggers.T15CiAssessTrigger.Decision t15Decision =
                            jchaos.watch.triggers.T15CiAssessTrigger.evaluate(
                                    assessJobId,
                                    candidate,
                                    prNumber,
                                    headSha,
                                    ciRunOpt,
                                    g1Holds,
                                    waiverEnabled,
                                    assessCount,
                                    maxAssessments);

                    LOG.debugf("watcher: PR #%d of %s at %s: CI assessment decision %s (%d of %d assessments)",
                            prNumber, candidate.bugId(), headSha, t15Decision.action(), assessCount, maxAssessments);
                    if (t15Decision.action() == jchaos.watch.triggers.T15CiAssessTrigger.Action.QUEUE_ASSESS
                            && t15Decision.target().isPresent()) {
                        if (ciEvidence != null && ciRunOpt.isPresent()) {
                            ciEvidence.ensureEvidence(candidate, ciRunOpt.get());
                        }
                        store.run(Durability.NORMAL, writer -> {
                            CiAssessJob.enqueue(writer, assessJobId, candidate.bugId(), t15Decision.target().get());
                        });
                        activeAssess = store.activeJob(candidate.bugId(), JobKind.CI_ASSESS);
                    } else if (activeAssess.isPresent() && ciEvidence != null && ciRunOpt.isPresent()) {
                        ciEvidence.ensureEvidence(candidate, ciRunOpt.get());
                    }

                    // T8: evaluate CI failure trigger (suppressed while ci-assess for this head is active)
                    boolean assessActive = activeAssess.isPresent()
                            && activeAssess.get().state().isActive()
                            && CiAssessJob.targetOf(activeAssess.get()).map(t -> t.headSha().equals(headSha)).orElse(false);
                    // A job that finished after this cycle processed the results has no decision yet: T8 waits for
                    // the next cycle, which grants or refuses the waiver first (a fix queued now would be wasted).
                    assessActive = assessActive || assessmentUndecided(candidate, headSha);

                    int fixCount = store.countJobs(candidate.bugId(), JobKind.FIX);
                    int maxFixAttempts = config.limits().maxFixAttempts();
                    String fixJobId = new Ulid(clock).next();
                    jchaos.watch.triggers.T8CiFailureTrigger.Decision decision = jchaos.watch.triggers.T8CiFailureTrigger.evaluate(
                            fixJobId,
                            candidate,
                            prNumber,
                            headSha,
                            ciRunOpt,
                            fixCount,
                            maxFixAttempts,
                            assessActive);
                    LOG.debugf("watcher: PR #%d of %s at %s: CI failure decision %s", prNumber, candidate.bugId(), headSha, decision.action());
                    if (decision.action() == jchaos.watch.triggers.T8CiFailureTrigger.Action.QUEUE_FIX && decision.job().isPresent()) {
                        store.run(Durability.NORMAL, writer -> {
                            InsertJobResult res = writer.insertJob(decision.job().get());
                            if (res == InsertJobResult.INSERTED) {
                                writer.updateCandidate(candidate.bugId(), Optional.of(candidate.status()), CandidatePatch.status(CandidateStatus.FIXING));
                                writer.appendEvent(new NewEvent(
                                        EventTypes.JOB_QUEUED,
                                        Optional.of(candidate.bugId()),
                                        Optional.of(fixJobId),
                                        Map.of("kind", JobKind.FIX.wire(), "attempt", String.valueOf(fixCount + 1), "reason", "ci_failed")
                                ));
                                writer.appendEvent(new NewEvent(
                                        EventTypes.STATUS_CHANGED,
                                        Optional.of(candidate.bugId()),
                                        Optional.of(fixJobId),
                                        Map.of("from", candidate.status().wire(), "to", CandidateStatus.FIXING.wire(), "reason", "ci_failed")
                                ));
                            }
                        });
                    } else if (decision.action() == jchaos.watch.triggers.T8CiFailureTrigger.Action.CLOSE_CEILING_REACHED) {
                        OpContext ctx = OpContext.bug(candidate.bugId());
                        gateway.closePull(ctx, prNumber, "Max fix attempts reached on CI failure");
                        pullSnapshot.remove(prNumber);
                        store.run(Durability.NORMAL, writer -> {
                            writer.updateCandidate(candidate.bugId(), Optional.empty(), CandidatePatch.status(CandidateStatus.CLOSED).setFailureReason("max_fix_attempts_reached"));
                            cancelActiveJobs(writer, candidate.bugId(), "max_fix_attempts_reached");
                            writer.appendEvent(new NewEvent(
                                    EventTypes.STATUS_CHANGED,
                                    Optional.of(candidate.bugId()),
                                    Optional.empty(),
                                    Map.of("to", CandidateStatus.CLOSED.wire(), "reason", "max_fix_attempts_reached")
                            ));
                            writer.appendEvent(NewEvent.of(EventTypes.PR_CLOSED)
                                    .bug(candidate.bugId())
                                    .with("pr", prNumber)
                                    .with("reason", "max_fix_attempts_reached"));
                        });
                        if (resultProcessor != null) {
                            resultProcessor.closeCandidateIssue(candidate.bugId(), CandidateStatus.CLOSED, "max_fix_attempts_reached");
                        }
                    }
                });
            }
        }

        // Poll CI for active version-bump PRs
        jchaos.release.Schedule schedule = jchaos.release.Schedule.of(
                config.release().schedule(),
                config.repo().tagPrefix().orElse(""),
                config.scan().since()
        );
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        for (jchaos.release.ScheduledRelease rel : schedule.entries()) {
            Optional<String> bumpJsonOpt = store.syncState("release_bump:" + rel.tag());
            if (bumpJsonOpt.isPresent()) {
                try {
                    jchaos.release.ReleaseBumpRecord bump = mapper.readValue(bumpJsonOpt.get(), jchaos.release.ReleaseBumpRecord.class);
                    if (bump.state() == jchaos.release.BumpState.OPENED && bump.bumpPr() != null && bump.bumpBranch() != null) {
                        Optional<String> remoteHead = resolveBranchHead(bump.bumpBranch(), branchSnapshot);
                        remoteHead.ifPresent(headSha -> {
                            Optional<CiRun> existing = store.ciRun(bump.bumpPr(), headSha);
                            if (existing.isEmpty() || !"completed".equalsIgnoreCase(existing.get().status().orElse(""))) {
                                String baseSha = bump.baseSha();
                                if (baseSha == null) {
                                    baseSha = resolveOriginBase().orElse(null);
                                }
                                ciTracker.pollCi(bump.bumpPr(), headSha, Optional.ofNullable(baseSha));
                            }
                        });
                    }
                } catch (Exception e) {
                    // ignore
                }
            }
        }
    }

    private void evaluateCiTimeouts(Instant now, Map<String, String> branchSnapshot, Map<Integer, PullSnapshot> pullSnapshot) {
        if (store.syncState(SyncKeys.DISPATCH_PAUSED).filter("true"::equals).isPresent()) {
            LOG.debugf("watcher: dispatching is paused, CI timeouts are not evaluated");
            return;
        }

        List<Candidate> open = store.candidatesByStatus(Set.of(
                CandidateStatus.PR_OPEN,
                CandidateStatus.REVIEWING));

        for (Candidate candidate : open) {
            if (candidate.prNumber().isPresent() && candidate.branch().isPresent()) {
                int prNumber = candidate.prNumber().getAsInt();
                String branch = candidate.branch().get();

                if (candidate.issueNumber().isPresent()) {
                    Optional<IssueSnapshot> issueOpt = resolveIssue(candidate.issueNumber().getAsInt());
                    if (issueOpt.isPresent()) {
                        IssueSnapshot issue = issueOpt.get();
                        if (!issue.open() || issue.labels().contains(Labels.JCHAOS_PAUSED)) {
                            continue;
                        }
                    }
                }

                Optional<PullSnapshot> pullOpt = resolvePull(prNumber, pullSnapshot);
                if (pullOpt.isPresent()) {
                    PullSnapshot pull = pullOpt.get();
                    if (!pull.open() || pull.merged() || pull.labels().contains(Labels.JCHAOS_PAUSED)) {
                        continue;
                    }
                }

                Optional<String> remoteHead = resolveBranchHead(branch, branchSnapshot);
                if (remoteHead.isEmpty()) {
                    continue;
                }
                String headSha = remoteHead.get();
                Optional<CiRun> ciRunOpt = store.ciRun(prNumber, headSha);
                Instant pushTime = resolvePushTime(candidate, headSha);

                jchaos.watch.triggers.T14CiUnavailableTrigger.Action action =
                        jchaos.watch.triggers.T14CiUnavailableTrigger.evaluate(
                                prNumber,
                                headSha,
                                pushTime,
                                ciRunOpt,
                                now,
                                config.ci().startTimeout(),
                                config.ci().timeout(),
                                candidate.ciRetriggers(),
                                config.limits().maxCiRetriggers());

                LOG.debugf("watcher: PR #%d of %s at %s: CI timeout decision %s", prNumber, candidate.bugId(), headSha, action);
                if (action == jchaos.watch.triggers.T14CiUnavailableTrigger.Action.RETRIGGER_CI) {
                    // Run the failed jobs of the head's completed CI run again: the head does not change
                    boolean rerun;
                    try {
                        rerun = recordedPushOf(candidate.bugId(), branch).isEmpty()
                                && CiRerun.rerunFailedJobs(store, gateway, config, clock,
                                        OpContext.bug(candidate.bugId()), prNumber, headSha);
                    } catch (Exception e) {
                        LOG.warn("failed to re-run the failed CI jobs for " + candidate.bugId(), e);
                        continue;
                    }
                    if (rerun) {
                        int retriggers = candidate.ciRetriggers() + 1;
                        store.run(Durability.NORMAL, writer -> {
                            writer.updateCandidate(candidate.bugId(), Optional.empty(), CandidatePatch.create().setCiRetriggers(retriggers));
                            writer.appendEvent(new NewEvent(
                                    EventTypes.STATUS_CHANGED,
                                    Optional.of(candidate.bugId()),
                                    Optional.empty(),
                                    Map.of("reason", "ci_timeout_retriggered", "ci_retriggers", String.valueOf(retriggers), "head_sha", headSha)
                            ));
                            writer.appendEvent(NewEvent.of(EventTypes.CI_RETRIGGER)
                                    .bug(candidate.bugId())
                                    .with("head_sha", headSha)
                                    .with("count", retriggers)
                                    .with("cause", "ci_unavailable")
                                    .with("method", "rerun_failed_jobs"));
                        });
                    } else if (mirror != null) {
                        try {
                            String newSha = recordedPushOf(candidate.bugId(), branch).orElseGet(() -> {
                                return mirror.createEmptyCommit(headSha, "Retrigger CI\n\nAssisted-by: IBM Bob");
                            });
                            OpContext ctx = OpContext.bug(candidate.bugId());
                            gateway.pushBranch(ctx, branch, newSha, true);
                            branchSnapshot.put(branch, newSha);
                            gateway.setPullLabels(ctx, prNumber, LabelMirror.pullLabelsFor(false, false, candidate.security()));
                            pullSnapshot.remove(prNumber);
                            int retriggers = candidate.ciRetriggers() + 1;
                            store.run(Durability.NORMAL, writer -> {
                                writer.updateCandidate(candidate.bugId(), Optional.empty(), CandidatePatch.create().setCiRetriggers(retriggers));
                                writer.appendEvent(new NewEvent(
                                        EventTypes.STATUS_CHANGED,
                                        Optional.of(candidate.bugId()),
                                        Optional.empty(),
                                        Map.of("reason", "ci_timeout_retriggered", "ci_retriggers", String.valueOf(retriggers), "head_sha", newSha)
                                ));
                                writer.appendEvent(NewEvent.of(EventTypes.BRANCH_PUSHED)
                                        .bug(candidate.bugId())
                                        .with("branch", branch)
                                        .with("pr", prNumber)
                                        .with("head_sha", newSha));
                                writer.appendEvent(NewEvent.of(EventTypes.CI_RETRIGGER)
                                        .bug(candidate.bugId())
                                        .with("head_sha", newSha)
                                        .with("count", retriggers)
                                        .with("cause", "ci_unavailable"));
                            });
                        } catch (Exception e) {
                            LOG.warn("failed to retrigger CI for " + candidate.bugId(), e);
                        }
                    }
                } else if (action == jchaos.watch.triggers.T14CiUnavailableTrigger.Action.FAIL_CI_UNAVAILABLE) {
                    OpContext ctx = OpContext.bug(candidate.bugId());
                    gateway.closePull(ctx, prNumber, "CI run timed out or unavailable");
                    pullSnapshot.remove(prNumber);
                    store.run(Durability.NORMAL, writer -> {
                        writer.updateCandidate(candidate.bugId(), Optional.empty(),
                                CandidatePatch.status(CandidateStatus.FAILED).setFailureReason("CI_UNAVAILABLE"));
                        cancelActiveJobs(writer, candidate.bugId(), "CI_UNAVAILABLE");
                        writer.appendEvent(new NewEvent(
                                EventTypes.STATUS_CHANGED,
                                Optional.of(candidate.bugId()),
                                Optional.empty(),
                                Map.of("to", CandidateStatus.FAILED.wire(), "reason", "CI_UNAVAILABLE")
                        ));
                        writer.appendEvent(NewEvent.of(EventTypes.PR_CLOSED)
                                .bug(candidate.bugId())
                                .with("pr", prNumber)
                                .with("reason", "CI_UNAVAILABLE"));
                    });
                    if (resultProcessor != null) {
                        resultProcessor.closeCandidateIssue(candidate.bugId(), CandidateStatus.FAILED, "CI_UNAVAILABLE");
                    }
                }
            }
        }
    }

    /**
     * When CI was last started for the head: its push, the latest re-run of its failed jobs, or the master sync
     * that created it. A master sync records the head it replaced, so any other head is the one it produced.
     */
    private Instant resolvePushTime(Candidate candidate, String headSha) {
        for (Event event : store.eventsOf(candidate.bugId(), 500)) {
            boolean push = EventTypes.BRANCH_PUSHED.equals(event.type()) || EventTypes.CI_RETRIGGER.equals(event.type());
            if (push || EventTypes.BRANCH_UPDATED.equals(event.type())) {
                try {
                    JsonNode detail = JSON.readTree(event.detailJson().orElse("{}"));
                    if (headSha.equals(detail.path("head_sha").asText()) == push) {
                        return event.ts();
                    }
                } catch (Exception ignored) {
                }
            }
        }
        for (Event event : store.eventsOf(candidate.bugId(), 500)) {
            if (EventTypes.BRANCH_PUSHED.equals(event.type())) {
                return event.ts();
            }
        }
        return candidate.createdAt();
    }

    private Optional<String> recordedPushOf(String bugId, String branch) {
        for (Event event : store.openIntents()) {
            if (event.bugId().filter(bugId::equals).isPresent()) {
                try {
                    JsonNode detail = JSON.readTree(event.detailJson().orElse("{}"));
                    if ("push_branch".equals(detail.path("action").asText())) {
                        String target = detail.path("target").asText();
                        if (target.startsWith(branch + ":") && target.length() > branch.length() + 1) {
                            return Optional.of(target.substring(branch.length() + 1));
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }
        for (Event event : store.eventsOf(bugId, 50)) {
            if (EventTypes.INTENT.equals(event.type())) {
                try {
                    JsonNode detail = JSON.readTree(event.detailJson().orElse("{}"));
                    if ("push_branch".equals(detail.path("action").asText())) {
                        String target = detail.path("target").asText();
                        if (target.startsWith(branch + ":") && target.length() > branch.length() + 1) {
                            return Optional.of(target.substring(branch.length() + 1));
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return Optional.empty();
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
