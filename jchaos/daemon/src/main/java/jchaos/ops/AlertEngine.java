package jchaos.ops;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import jchaos.config.JchaosConfig;
import jchaos.github.Created;
import jchaos.github.GitHubGateway;
import jchaos.github.IssueSnapshot;
import jchaos.github.Labels;
import jchaos.github.OpContext;
import jchaos.model.CandidateStatus;
import jchaos.model.JobState;
import jchaos.publish.Templates;
import jchaos.store.Candidate;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.NewEvent;
import jchaos.store.StateStore;
import jchaos.store.SyncKeys;
import org.jboss.logging.Logger;

/**
 * Central alerting engine that monitors operational health and alert conditions (architecture 12, 14.5).
 *
 * <p>Idempotently opens or comments on the {@code [jchaos] ALERT} issue via {@link GitHubGateway},
 * records {@code alert_issue} in {@code sync_state}, and appends an {@code alert_raised} event.
 */
@ApplicationScoped
public class AlertEngine {

    private static final Logger LOG = Logger.getLogger(AlertEngine.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final GitHubGateway gateway;
    private final StateStore store;
    private final JchaosConfig config;
    private final Clock clock;

    /** The dedupe keys already raised, so that an evaluation every few minutes does not repeat an alert. */
    private final Set<String> raised = new HashSet<>();

    @Inject
    public AlertEngine(GitHubGateway gateway, StateStore store, JchaosConfig config, Clock clock) {
        this.gateway = Objects.requireNonNull(gateway, "gateway");
        this.store = Objects.requireNonNull(store, "store");
        this.config = Objects.requireNonNull(config, "config");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Idempotently opens or comments on the {@code [jchaos] ALERT} issue, updates {@code sync_state},
     * and records an {@code alert_raised} event. A {@code dedupeKey} that was raised before (in this process, or
     * recorded in an earlier {@code alert_raised} event) raises nothing.
     *
     * @return the alert issue number, or 0 if the key was raised before and no issue is recorded
     */
    public synchronized int raiseAlert(OpContext ctx, String rule, String details, String dedupeKey) {
        if (raised.contains(dedupeKey) || recordedInEvents(dedupeKey)) {
            raised.add(dedupeKey);
            return store.syncState(SyncKeys.ALERT_ISSUE).map(AlertEngine::issueNumber).orElse(0);
        }
        Instant now = Instant.now(clock);
        Optional<String> storedIssueNum = store.syncState(SyncKeys.ALERT_ISSUE);
        int issueNumber;
        Optional<IssueSnapshot> existingIssue = Optional.empty();

        if (storedIssueNum.isPresent()) {
            try {
                int num = Integer.parseInt(storedIssueNum.get());
                existingIssue = gateway.issue(num);
            } catch (NumberFormatException ignored) {}
        }

        if (existingIssue.isEmpty()) {
            existingIssue = gateway.findIssueByTitle(Templates.alertIssueTitle());
        }

        if (existingIssue.isPresent()) {
            issueNumber = existingIssue.get().number();
            store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.ALERT_ISSUE, String.valueOf(issueNumber)));
            String commentBody = Templates.alertBody(rule, details, now);
            gateway.ensureComment(ctx, issueNumber, dedupeKey, commentBody);
        } else {
            String issueBody = Templates.alertBody(rule, details, now);
            Created<IssueSnapshot> created = gateway.ensureIssueByTitle(ctx, Templates.alertIssueTitle(), issueBody, Set.of());
            issueNumber = created.value().number();
            store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.ALERT_ISSUE, String.valueOf(issueNumber)));
        }

        store.appendEvent(NewEvent.of(EventTypes.ALERT_RAISED)
                .with("rule", rule)
                .with("issue", issueNumber)
                .with("details", details)
                .with("dedupe", dedupeKey));
        raised.add(dedupeKey);

        LOG.warnf("Alert raised for rule '%s' on issue #%d: %s", rule, issueNumber, details);
        return issueNumber;
    }

    private static int issueNumber(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Whether an earlier {@code alert_raised} event of this engine carries {@code dedupeKey}. */
    private boolean recordedInEvents(String dedupeKey) {
        long after = 0;
        while (true) {
            List<Event> page = store.eventsByType(EventTypes.ALERT_RAISED, after, 500);
            for (Event event : page) {
                if (event.detailJson().isPresent()) {
                    try {
                        if (dedupeKey.equals(JSON.readTree(event.detailJson().get()).path("dedupe").asText(null))) {
                            return true;
                        }
                    } catch (Exception ignored) {
                        // an unreadable event cannot carry the key
                    }
                }
                after = event.id();
            }
            if (page.size() < 500) {
                return false;
            }
        }
    }

    /**
     * Evaluates all automatic alert rules (architecture 12).
     */
    public void evaluateAll(OpContext ctx) {
        Instant now = Instant.now(clock);

        checkBobUnavailableStreak(ctx);
        checkScanStalled(ctx, now);
        checkJobLostTwice(ctx);
        checkRepeatedOom(ctx, now.minus(Duration.ofHours(24)));
        checkCiUnavailable(ctx);
        checkCiAssessUnavailable(ctx, now);
        checkDbRebuilt(ctx);
        checkMissingRequiredLabels(ctx);
        checkGitHubUnreachable(ctx, now);
        checkDiskGuard(ctx);
        checkReleaseAlerts(ctx);
        checkUpstreamForcePush(ctx);
    }

    /**
     * Alert rule: {@code bob_unavailable_streak >= 3}.
     */
    public void checkBobUnavailableStreak(OpContext ctx) {
        Optional<String> streakVal = store.syncState(SyncKeys.BOB_UNAVAILABLE_STREAK);
        if (streakVal.isPresent()) {
            try {
                int streak = Integer.parseInt(streakVal.get());
                if (streak >= 3) {
                    raiseAlert(
                            ctx,
                            "bob_unavailable_streak",
                            "Bob API authentication or outage error occurred " + streak + " consecutive times. Dispatcher paused.",
                            "bob_unavailable_streak:" + streak);
                }
            } catch (NumberFormatException ignored) {}
        }
    }

    /**
     * Alert rule: No daily scan succeeded in 36 hours.
     */
    public void checkScanStalled(OpContext ctx, Instant now) {
        Optional<String> scanSince = store.syncState(SyncKeys.SCAN_SINCE);
        if (scanSince.isEmpty()) {
            return;
        }

        Optional<String> lastScanOk = store.syncState(SyncKeys.LAST_SCAN_OK);
        if (lastScanOk.isEmpty()) {
            raiseAlert(
                    ctx,
                    "scan_stalled",
                    "No daily scan has completed successfully yet, though scan_since is configured as " + scanSince.get(),
                    "scan_stalled:never");
            return;
        }

        try {
            Instant lastScan = Instant.parse(lastScanOk.get());
            if (now.isAfter(lastScan.plus(Duration.ofHours(36)))) {
                raiseAlert(
                        ctx,
                        "scan_stalled",
                        "No scan has succeeded in over 36 hours. Last successful scan was at " + lastScan,
                        "scan_stalled:" + lastScan);
            }
        } catch (Exception ignored) {}
    }

    /**
     * Alert rule: A job was LOST twice.
     */
    public void checkJobLostTwice(OpContext ctx) {
        List<Job> lostJobs = store.jobsByState(EnumSet.of(JobState.LOST));
        for (Job job : lostJobs) {
            if (job.attempt() >= 2) {
                raiseAlert(
                        ctx,
                        "job_lost_twice",
                        "Job " + job.jobId() + " (" + job.kind() + " for " + job.bugId() + ") was LOST at attempt " + job.attempt(),
                        "job_lost_twice:" + job.jobId() + ":" + job.attempt());
            }
        }
    }

    /**
     * Alert rule: Repeated OOM kills across multiple candidates.
     */
    public void checkRepeatedOom(OpContext ctx, Instant since) {
        List<Event> crashEvents = allEventsOfType(EventTypes.CONTAINER_CRASH);
        Set<String> oomBugIds = new HashSet<>();

        for (Event event : crashEvents) {
            if (event.ts().isBefore(since) || event.bugId().isEmpty()) {
                continue;
            }
            if (event.detailJson().isPresent()) {
                try {
                    JsonNode node = JSON.readTree(event.detailJson().get());
                    if (node.path("oom_killed").asBoolean(false)) {
                        oomBugIds.add(event.bugId().get());
                    }
                } catch (Exception ignored) {}
            }
        }

        if (oomBugIds.size() >= 2) {
            raiseAlert(
                    ctx,
                    "repeated_oom",
                    "Repeated OOM container kills detected across " + oomBugIds.size() + " candidates: " + oomBugIds,
                    "repeated_oom:" + oomBugIds.size());
        }
    }

    /**
     * Alert rule: Candidate failed with CI_UNAVAILABLE.
     */
    public void checkCiUnavailable(OpContext ctx) {
        List<Candidate> failed = store.candidatesByStatus(EnumSet.of(CandidateStatus.FAILED));
        for (Candidate c : failed) {
            if (c.failureReason().isPresent() && c.failureReason().get().contains("CI_UNAVAILABLE")) {
                raiseAlert(
                        ctx,
                        "ci_unavailable",
                        "Candidate " + c.bugId() + " failed due to CI unavailability (all retriggers exhausted).",
                        "ci_unavailable:" + c.bugId());
            }
        }
    }

    /**
     * Alert rule: {@code ci_assess_unavailable} events for 3 different PRs within 24 hours (architecture 12). Computed
     * from the events on each evaluation, with no {@code sync_state} key; a single event raises nothing, because the
     * assessment is advisory and the PR continues on T8. The dedupe key is the event that brought the window to 3
     * different PRs, so further events of the same episode raise nothing again.
     */
    public void checkCiAssessUnavailable(OpContext ctx, Instant now) {
        Instant since = now.minus(Duration.ofHours(24));
        Set<Integer> prs = new java.util.TreeSet<>();
        for (Event event : allEventsOfType(EventTypes.CI_ASSESS_UNAVAILABLE)) {
            if (event.ts().isBefore(since) || event.detailJson().isEmpty()) {
                continue;
            }
            try {
                int pr = JSON.readTree(event.detailJson().get()).path("pr_number").asInt(0);
                if (pr > 0) {
                    prs.add(pr);
                }
            } catch (Exception ignored) {
                // an unreadable event names no PR
            }
            if (prs.size() >= 3) {
                raiseAlert(
                        ctx,
                        "ci_assess_unavailable",
                        "CI assessments were unavailable for " + prs.size() + " different PRs within 24 hours: " + prs
                                + ". The PRs continue on the CI failure path (T8).",
                        "ci_assess_unavailable:" + event.id());
                return;
            }
        }
    }

    /**
     * Alert rule: Database was unusable and rebuilt. Every {@code db_rebuilt} event is read on each evaluation;
     * {@link #raiseAlert} dedupes by event id, so a rebuild already alerted on raises nothing.
     */
    public void checkDbRebuilt(OpContext ctx) {
        List<Event> rebuiltEvents = allEventsOfType(EventTypes.DB_REBUILT);
        for (Event e : rebuiltEvents) {
            raiseAlert(
                    ctx,
                    "db_rebuilt",
                    "State database was unusable and was rebuilt from GitHub issue markers at " + e.ts(),
                    "db_rebuilt:" + e.id());
        }
    }

    /**
     * Alert rule: Missing required repository label.
     */
    public void checkMissingRequiredLabels(OpContext ctx) {
        try {
            Set<String> remoteLabels = gateway.labels();
            for (String required : Labels.ALL) {
                if (!remoteLabels.contains(required)) {
                    raiseAlert(
                            ctx,
                            "missing_required_label",
                            "Required repository label is missing on remote: " + required,
                            "missing_required_label:" + required);
                }
            }
        } catch (Exception e) {
            LOG.warn("Could not fetch remote labels to verify required labels", e);
        }
    }

    /**
     * Alert rule: GitHub unreachable for > 15 minutes. The Publication Loop records the start of an outage in
     * {@code sync_state.github_unreachable_since} and removes the key when GitHub answers again.
     */
    public void checkGitHubUnreachable(OpContext ctx, Instant now) {
        Optional<String> sinceValue = store.syncState(SyncKeys.GITHUB_UNREACHABLE_SINCE);
        if (sinceValue.isEmpty()) {
            return;
        }
        Instant since;
        try {
            since = Instant.parse(sinceValue.get());
        } catch (RuntimeException e) {
            return;
        }
        if (now.isAfter(since.plus(Duration.ofMinutes(15)))) {
            raiseAlert(
                    ctx,
                    "github_unreachable_15m",
                    "GitHub API has been unreachable since " + since + " (> 15 minutes).",
                    "github_unreachable_15m:" + since);
        }
    }

    /**
     * Alert rule: Disk space below guard limit.
     */
    public void checkDiskGuard(OpContext ctx) {
        java.nio.file.Path home = config.home();
        if (!java.nio.file.Files.isDirectory(home)) {
            return;
        }
        try {
            long freeBytes = java.nio.file.Files.getFileStore(home).getUsableSpace();
            long requiredBytes = config.limits().minFreeGb() * (1L << 30);
            if (freeBytes < requiredBytes) {
                long freeGb = freeBytes / (1L << 30);
                raiseAlert(
                        ctx,
                        "disk_space_low",
                        "Free disk space under " + home + " is " + freeGb + " GiB, below guard limit of " + config.limits().minFreeGb() + " GiB",
                        "disk_space_low:" + freeGb);
            }
        } catch (Exception e) {
            LOG.warn("Could not check disk space for alert evaluation", e);
        }
    }

    /** Every event of {@code type}, oldest first, read page by page (the store returns the oldest events first). */
    private List<Event> allEventsOfType(String type) {
        List<Event> all = new ArrayList<>();
        long after = 0;
        while (true) {
            List<Event> page = store.eventsByType(type, after, 500);
            all.addAll(page);
            if (page.size() < 500) {
                return all;
            }
            after = page.get(page.size() - 1).id();
        }
    }

    /**
     * Alert rule: Release tag conflict or verification failure. Every such event is read on each evaluation (not only
     * the oldest few); {@link #raiseAlert} dedupes by event id, so an event already alerted on raises nothing.
     */
    public void checkReleaseAlerts(OpContext ctx) {
        List<Event> failedEvents = allEventsOfType(EventTypes.VERIFICATION_FAILED);
        for (Event e : failedEvents) {
            String tag = e.bugId().orElse("unknown");
            raiseAlert(
                    ctx,
                    "release_verification_failed",
                    "Release verification failed for tag " + tag + ": " + e.detailJson().orElse(""),
                    "release_verification_failed:" + tag + ":" + e.id());
        }

        List<Event> conflictEvents = allEventsOfType(EventTypes.TAG_CONFLICT);
        for (Event e : conflictEvents) {
            String tag = e.bugId().orElse("unknown");
            raiseAlert(
                    ctx,
                    "release_tag_conflict",
                    "Release tag conflict detected for tag " + tag + ": " + e.detailJson().orElse(""),
                    "release_tag_conflict:" + tag + ":" + e.id());
        }
    }

    /**
     * Alert rule: Upstream non-ancestor tip force-push detected. Only the events the scan wrote count: an event of this
     * engine carries an {@code issue} field and must not raise the alert again.
     */
    public void checkUpstreamForcePush(OpContext ctx) {
        List<Event> alertEvents = allEventsOfType(EventTypes.ALERT_RAISED);
        for (Event e : alertEvents) {
            if (e.detailJson().isPresent()) {
                try {
                    JsonNode node = JSON.readTree(e.detailJson().get());
                    if ("force_push_detected".equals(node.path("rule").asText()) && !node.has("issue")) {
                        raiseAlert(
                                ctx,
                                "force_push_detected",
                                "Upstream tip is not an ancestor of new tip. History rewrite or force-push detected.",
                                "force_push_detected:" + e.id());
                    }
                } catch (Exception ignored) {}
            }
        }
    }
}
