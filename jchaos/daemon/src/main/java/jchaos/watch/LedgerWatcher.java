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
import jchaos.github.GitHubGateway;
import jchaos.github.IssueSnapshot;
import jchaos.github.Labels;
import jchaos.github.Markers;
import jchaos.github.OpContext;
import jchaos.github.PullSnapshot;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.TriageVerdict;
import jchaos.model.Ulid;
import jchaos.result.JobContract;
import jchaos.result.JobResult;
import jchaos.result.Outcome;
import jchaos.store.Candidate;
import jchaos.store.CandidatePatch;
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
 * 6. Record the heartbeat.
 */
@ApplicationScoped
public class LedgerWatcher {

    private static final Logger LOG = Logger.getLogger(LedgerWatcher.class);

    private final StateStore store;
    private final GitHubGateway gateway;
    private final JchaosConfig config;
    private final Clock clock;

    @Inject
    public LedgerWatcher(StateStore store, GitHubGateway gateway, JchaosConfig config, Clock clock) {
        this.store = store;
        this.gateway = gateway;
        this.config = config;
        this.clock = clock;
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

            // Heartbeat: record sync_state keys last_watch_ok and last_heartbeat_at with current UTC timestamp on every cycle.
            store.run(Durability.NORMAL, writer -> {
                writer.putSyncState(SyncKeys.LAST_WATCH_OK, nowStr);
                writer.putSyncState("last_heartbeat_at", nowStr);
            });

            // 1. Check control issue pause/resume via jchaos-paused label
            checkControlIssue();

            // 2. Process conditional issues & system label protection
            processIssues(now);

            // 3. Process conditional pulls
            processPulls();

            // 4. Process candidate triage jobs & triage completed results
            processTriageResults();

        } catch (Exception e) {
            LOG.error("watcher cycle failed", e);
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
            Optional<String> isPausedStr = store.syncState(SyncKeys.DISPATCH_PAUSED);
            boolean currentlyPaused = isPausedStr.filter("true"::equals).isPresent();

            if (hasPauseLabel && !currentlyPaused) {
                store.run(Durability.NORMAL, writer -> {
                    writer.putSyncState(SyncKeys.DISPATCH_PAUSED, "true");
                    writer.appendEvent(new NewEvent(
                            EventTypes.PAUSED,
                            Optional.empty(),
                            Optional.empty(),
                            Map.of("source", "label")
                    ));
                });
            } else if (!hasPauseLabel && currentlyPaused) {
                store.run(Durability.NORMAL, writer -> {
                    writer.putSyncState(SyncKeys.DISPATCH_PAUSED, "false");
                    writer.appendEvent(new NewEvent(
                            EventTypes.RESUMED,
                            Optional.empty(),
                            Optional.empty(),
                            Map.of("source", "label")
                    ));
                });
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
                    CandidateStatus nextStatus = config.mode() == Mode.STAGE ? CandidateStatus.STAGED : CandidateStatus.QUEUED;
                    String reason = config.mode() == Mode.STAGE ? "triage_accepted_stage_mode" : "triage_accepted";

                    store.run(Durability.NORMAL, writer -> {
                        CandidatePatch patch = CandidatePatch.create()
                                .setTriage(TriageVerdict.ACCEPT, result.summary())
                                .setSecurity(isSecurity)
                                .setStatus(nextStatus);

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
}
