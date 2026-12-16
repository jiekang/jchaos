package jchaos.watch;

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
import jchaos.config.JchaosConfig;
import jchaos.config.Mode;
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
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.TriageVerdict;
import jchaos.model.Ulid;
import jchaos.publish.PublicationLoop;
import jchaos.result.JobContract;
import jchaos.result.JobResult;
import jchaos.result.Outcome;
import jchaos.store.Candidate;
import jchaos.store.CandidatePatch;
import jchaos.store.CandidatePrerequisite;
import jchaos.store.CiRun;
import jchaos.store.Durability;
import jchaos.store.EventTypes;
import jchaos.store.InsertJobResult;
import jchaos.store.Job;
import jchaos.store.NewEvent;
import jchaos.store.NewJob;
import jchaos.store.StateStore;
import jchaos.store.SyncKeys;
import org.jboss.logging.Logger;

/**
 * LedgerWatcher (architecture 4.4, implementation guide WP3.4).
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
            jchaos.release.ReleaseOrchestrator releaseOrchestrator) {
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
    }

    public LedgerWatcher(
            StateStore store,
            GitHubGateway gateway,
            JchaosConfig config,
            Clock clock,
            jchaos.watch.prereq.PrerequisiteService prereqService) {
        this(store, gateway, config, clock, prereqService, null, null, null, null, null, null, null);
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

            // Liveness: last_heartbeat_at is written on every cycle. last_watch_ok is written only at the end of a
            // cycle that completed, so a failing cycle (a bad token, GitHub down) leaves it stale for doctor and alerts.
            store.run(Durability.NORMAL, writer -> writer.putSyncState("last_heartbeat_at", nowStr));

            // 1. Check control issue pause/resume via jchaos-paused label
            checkControlIssue();

            // 2. Process conditional issues & system label protection
            processIssues(now);

            // 3. Process conditional pulls
            processPulls();

            // 4. Process candidate triage jobs & triage completed results
            processTriageResults();

            // 5. In production mode, promote staged candidates and run production pipeline
            if (config.mode() == Mode.PRODUCTION) {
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
                pollCiForOpenPrs();
                evaluateCiTimeouts(now);
                if (mergeTrain != null) {
                    mergeTrain.advanceTrain();
                }
                if (janitor != null) {
                    janitor.runJanitorPass();
                }
            }

            store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.LAST_WATCH_OK, nowStr));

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

    private void processIssues(Instant now) {
        Optional<String> watermarkStr = store.syncState(SyncKeys.ISSUES_WATERMARK);
        Optional<String> issuesEtag = store.syncState(SyncKeys.ISSUES_ETAG);
        Optional<Instant> since = watermarkStr.map(Instant::parse);

        Conditional<List<IssueSnapshot>> issuesConditional = gateway.backportIssues(since, issuesEtag);

        if (issuesConditional.etag().isPresent()) {
            store.run(Durability.NORMAL, writer -> {
                writer.putSyncState(SyncKeys.ISSUES_ETAG, issuesConditional.etag().get());
            });
        }

        if (issuesConditional.modified()) {
            List<IssueSnapshot> issues = issuesConditional.value().get();
            for (IssueSnapshot issue : issues) {
                processSingleIssue(issue);
            }
        }

        // Advance issues_watermark in sync_state with 2-minute safety overlap
        Instant newWatermark = now.minusSeconds(120);
        store.run(Durability.NORMAL, writer -> {
            writer.putSyncState(SyncKeys.ISSUES_WATERMARK, newWatermark.toString());
        });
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

        if (config.mode() == Mode.STAGE) {
            // Stage mode skips all PR-related triggers.
            return;
        }

        // In production mode, process PR-related triggers (WP4.3).
    }

    private void processTriageResults() {
        List<Candidate> discovered = store.candidatesByStatus(Set.of(CandidateStatus.DISCOVERED));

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

            if (authorJobOpt.isPresent()) {
                NewJob authorJob = authorJobOpt.get();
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

    private void pollCiForOpenPrs() {
        if (ciTracker == null) {
            return;
        }

        // Poll CI for active candidate PRs
        List<Candidate> open = store.candidatesByStatus(Set.of(
                CandidateStatus.PR_OPEN,
                CandidateStatus.REVIEWING,
                CandidateStatus.FIXING));

        for (Candidate candidate : open) {
            if (candidate.prNumber().isPresent() && candidate.branch().isPresent()) {
                int prNumber = candidate.prNumber().getAsInt();
                String branch = candidate.branch().get();
                Optional<String> remoteHead = gateway.remoteBranch(branch);
                remoteHead.ifPresent(headSha -> {
                    ciTracker.pollCi(prNumber, headSha);
                    Optional<CiRun> ciRunOpt = store.ciRun(prNumber, headSha);
                    int fixCount = store.countJobs(candidate.bugId(), JobKind.FIX);
                    int maxFixAttempts = config.limits().maxFixAttempts();
                    String jobId = new Ulid(clock).next();
                    jchaos.watch.triggers.T8CiFailureTrigger.Decision decision = jchaos.watch.triggers.T8CiFailureTrigger.evaluate(
                            jobId,
                            candidate,
                            prNumber,
                            headSha,
                            ciRunOpt,
                            fixCount,
                            maxFixAttempts);
                    if (decision.action() == jchaos.watch.triggers.T8CiFailureTrigger.Action.QUEUE_FIX && decision.job().isPresent()) {
                        store.run(Durability.NORMAL, writer -> {
                            InsertJobResult res = writer.insertJob(decision.job().get());
                            if (res == InsertJobResult.INSERTED) {
                                writer.updateCandidate(candidate.bugId(), Optional.of(candidate.status()), CandidatePatch.status(CandidateStatus.FIXING));
                                writer.appendEvent(new NewEvent(
                                        EventTypes.JOB_QUEUED,
                                        Optional.of(candidate.bugId()),
                                        Optional.of(jobId),
                                        Map.of("kind", JobKind.FIX.wire(), "attempt", String.valueOf(fixCount + 1), "reason", "ci_failed")
                                ));
                                writer.appendEvent(new NewEvent(
                                        EventTypes.STATUS_CHANGED,
                                        Optional.of(candidate.bugId()),
                                        Optional.of(jobId),
                                        Map.of("from", candidate.status().wire(), "to", CandidateStatus.FIXING.wire(), "reason", "ci_failed")
                                ));
                            }
                        });
                    } else if (decision.action() == jchaos.watch.triggers.T8CiFailureTrigger.Action.CLOSE_CEILING_REACHED) {
                        OpContext ctx = OpContext.bug(candidate.bugId());
                        gateway.closePull(ctx, prNumber, "Max fix attempts reached on CI failure");
                        store.run(Durability.NORMAL, writer -> {
                            writer.updateCandidate(candidate.bugId(), Optional.empty(), CandidatePatch.status(CandidateStatus.CLOSED).setFailureReason("max_fix_attempts_reached"));
                            writer.appendEvent(new NewEvent(
                                    EventTypes.STATUS_CHANGED,
                                    Optional.of(candidate.bugId()),
                                    Optional.empty(),
                                    Map.of("to", CandidateStatus.CLOSED.wire(), "reason", "max_fix_attempts_reached")
                            ));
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
                        Optional<String> remoteHead = gateway.remoteBranch(bump.bumpBranch());
                        remoteHead.ifPresent(headSha -> ciTracker.pollCi(bump.bumpPr(), headSha));
                    }
                } catch (Exception e) {
                    // ignore
                }
            }
        }
    }

    private void evaluateCiTimeouts(Instant now) {
        List<Candidate> open = store.candidatesByStatus(Set.of(
                CandidateStatus.PR_OPEN,
                CandidateStatus.REVIEWING));

        for (Candidate candidate : open) {
            if (candidate.prNumber().isPresent() && candidate.branch().isPresent()) {
                int prNumber = candidate.prNumber().getAsInt();
                String branch = candidate.branch().get();
                Optional<String> remoteHead = gateway.remoteBranch(branch);
                if (remoteHead.isEmpty()) {
                    continue;
                }
                String headSha = remoteHead.get();
                Optional<CiRun> ciRunOpt = store.ciRun(prNumber, headSha);

                jchaos.watch.triggers.T14CiUnavailableTrigger.Action action =
                        jchaos.watch.triggers.T14CiUnavailableTrigger.evaluate(
                                prNumber,
                                headSha,
                                candidate.updatedAt(),
                                ciRunOpt,
                                now,
                                config.ci().startTimeout(),
                                config.ci().timeout(),
                                candidate.ciRetriggers(),
                                config.limits().maxCiRetriggers());

                if (action == jchaos.watch.triggers.T14CiUnavailableTrigger.Action.RETRIGGER_CI) {
                    if (mirror != null) {
                        try {
                            String newSha = mirror.createEmptyCommit(headSha, "Retrigger CI\n\nAssisted-by: IBM Bob");
                            OpContext ctx = OpContext.bug(candidate.bugId());
                            gateway.pushBranch(ctx, branch, newSha, true);
                            int retriggers = candidate.ciRetriggers() + 1;
                            store.run(Durability.NORMAL, writer -> {
                                writer.updateCandidate(candidate.bugId(), Optional.empty(), CandidatePatch.create().setCiRetriggers(retriggers));
                                writer.appendEvent(new NewEvent(
                                        EventTypes.STATUS_CHANGED,
                                        Optional.of(candidate.bugId()),
                                        Optional.empty(),
                                        Map.of("reason", "ci_timeout_retriggered", "ci_retriggers", String.valueOf(retriggers), "head_sha", newSha)
                                ));
                            });
                        } catch (Exception e) {
                            LOG.warn("failed to retrigger CI for " + candidate.bugId(), e);
                        }
                    }
                } else if (action == jchaos.watch.triggers.T14CiUnavailableTrigger.Action.FAIL_CI_UNAVAILABLE) {
                    OpContext ctx = OpContext.bug(candidate.bugId());
                    gateway.closePull(ctx, prNumber, "CI run timed out or unavailable");
                    store.run(Durability.NORMAL, writer -> {
                        writer.updateCandidate(candidate.bugId(), Optional.empty(),
                                CandidatePatch.status(CandidateStatus.FAILED).setFailureReason("CI_UNAVAILABLE"));
                        writer.appendEvent(new NewEvent(
                                EventTypes.STATUS_CHANGED,
                                Optional.of(candidate.bugId()),
                                Optional.empty(),
                                Map.of("to", CandidateStatus.FAILED.wire(), "reason", "CI_UNAVAILABLE")
                        ));
                    });
                    if (resultProcessor != null) {
                        resultProcessor.closeCandidateIssue(candidate.bugId(), CandidateStatus.FAILED, "CI_UNAVAILABLE");
                    }
                }
            }
        }
    }
}
