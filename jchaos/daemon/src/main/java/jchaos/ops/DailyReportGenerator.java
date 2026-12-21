package jchaos.ops;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import jchaos.config.JchaosConfig;
import jchaos.config.Mode;
import jchaos.github.Created;
import jchaos.github.GitHubGateway;
import jchaos.github.IssueSnapshot;
import jchaos.github.OpContext;
import jchaos.model.CandidateStatus;
import jchaos.model.JobState;
import jchaos.publish.Templates;
import jchaos.store.Candidate;
import jchaos.store.DailyStats;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.StateStore;
import org.jboss.logging.Logger;

/**
 * Generates and publishes the comprehensive 24-hour daily operational report (architecture 12).
 */
@ApplicationScoped
public class DailyReportGenerator {

    private static final Logger LOG = Logger.getLogger(DailyReportGenerator.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final StateStore store;
    private final GitHubGateway gateway;
    private final JchaosConfig config;
    private final Clock clock;

    @Inject
    public DailyReportGenerator(StateStore store, GitHubGateway gateway, JchaosConfig config, Clock clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.gateway = Objects.requireNonNull(gateway, "gateway");
        this.config = Objects.requireNonNull(config, "config");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Computes the operational data for {@code date}.
     */
    public Templates.DailyReportData computeReportData(LocalDate date) {
        Instant start = date.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant end = date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        boolean stageMode = config.mode() == Mode.STAGE;

        Optional<DailyStats> statsOpt = store.dailyStats(date);
        int jobsStarted = statsOpt.map(DailyStats::jobsStarted).orElse(0);
        long tokensUsed = statsOpt.map(s -> s.tokensUsed().orElse(0L)).orElse(0L);
        double costUsed = statsOpt.map(s -> s.costUsed().orElse(0.0)).orElse(0.0);
        int turnsUsed = statsOpt.map(s -> s.turnsUsed().orElse(0)).orElse(0);

        int scansCompleted = (int) store.countEvents(EventTypes.SCAN_COMPLETED, start, end);
        int scansStarted = (int) store.countEvents(EventTypes.SCAN_STARTED, start, end);
        int duplicateBugCommits = (int) store.countEvents(EventTypes.DUPLICATE_BUG_COMMIT, start, end);
        int jobsSucceeded = (int) store.countEvents(EventTypes.JOB_SUCCEEDED, start, end);
        int jobsFailed = (int) store.countEvents(EventTypes.JOB_FAILED, start, end);
        int jobsLost = (int) store.countEvents(EventTypes.JOB_LOST, start, end);
        int jobsInterrupted = (int) store.countEvents(EventTypes.JOB_INTERRUPTED, start, end);
        int jobsCancelled = (int) store.countEvents(EventTypes.JOB_CANCELLED, start, end);
        int containerCrashes = (int) store.countEvents(EventTypes.CONTAINER_CRASH, start, end);
        int prsOpened = (int) store.countEvents(EventTypes.PR_OPENED, start, end);
        int prsMerged = (int) store.countEvents(EventTypes.PR_MERGED, start, end);
        int prsClosed = (int) store.countEvents(EventTypes.PR_CLOSED, start, end);
        int ciRetriggers = (int) store.countEvents(EventTypes.CI_RETRIGGER, start, end);
        int stageBlockedOperations = (int) store.countEvents(EventTypes.STAGE_BLOCKED, start, end);

        // Calculate triage verdicts
        int triageAccepted = 0;
        int triageExcluded = 0;
        int triageSecurity = 0;
        List<Event> triageEvents = store.eventsBetween(EventTypes.TRIAGE_VERDICT, start, end);
        for (Event event : triageEvents) {
            if (event.detailJson().isPresent()) {
                try {
                    JsonNode node = JSON.readTree(event.detailJson().get());
                    String outcome = node.path("outcome").asText();
                    if ("ACCEPT".equalsIgnoreCase(outcome)) triageAccepted++;
                    else if ("EXCLUDE".equalsIgnoreCase(outcome)) triageExcluded++;
                    if (node.path("security").asBoolean(false)) triageSecurity++;
                } catch (Exception ignored) {}
            }
        }

        // Calculate OOM kills and limit reached
        int oomKills = 0;
        List<Event> crashEvents = store.eventsBetween(EventTypes.CONTAINER_CRASH, start, end);
        for (Event event : crashEvents) {
            if (event.detailJson().isPresent()) {
                try {
                    JsonNode node = JSON.readTree(event.detailJson().get());
                    if (node.path("oom_killed").asBoolean(false)) {
                        oomKills++;
                    }
                } catch (Exception ignored) {}
            }
        }

        int limitReached = 0;
        List<Event> failedEvents = store.eventsBetween(EventTypes.JOB_FAILED, start, end);
        for (Event event : failedEvents) {
            if (event.detailJson().isPresent()) {
                try {
                    JsonNode node = JSON.readTree(event.detailJson().get());
                    String reason = node.path("failure_reason").asText("");
                    if (reason.contains("LIMIT_REACHED") || reason.contains("TURNS_EXHAUSTED") || reason.contains("COST_EXHAUSTED")) {
                        limitReached++;
                    }
                } catch (Exception ignored) {}
            }
        }

        // Calculate CI_UNRELATED
        int ciUnrelated = 0;
        List<Event> retriggerEvents = store.eventsBetween(EventTypes.CI_RETRIGGER, start, end);
        for (Event event : retriggerEvents) {
            if (event.detailJson().isPresent()) {
                try {
                    JsonNode node = JSON.readTree(event.detailJson().get());
                    if ("ci_unrelated".equalsIgnoreCase(node.path("cause").asText())) {
                        ciUnrelated++;
                    }
                } catch (Exception ignored) {}
            }
        }

        // Queue depth and in-flight
        List<Job> queued = store.jobsByState(EnumSet.of(JobState.QUEUED));
        List<Job> running = store.jobsByState(EnumSet.of(JobState.RUNNING));
        List<Candidate> allCandidates = store.candidatesByStatus(EnumSet.allOf(CandidateStatus.class));
        int inFlightCandidates = (int) allCandidates.stream().filter(c -> !c.status().isTerminal()).count();
        int stagedCandidates = (int) allCandidates.stream().filter(c -> c.status() == CandidateStatus.STAGED).count();

        // Release activity
        Optional<String> releaseActivity = Optional.empty();
        long tagged = store.countEvents(EventTypes.RELEASE_TAGGED, start, end);
        long verifying = store.countEvents(EventTypes.RELEASE_VERIFYING, start, end);
        long failVerif = store.countEvents(EventTypes.VERIFICATION_FAILED, start, end);
        if (tagged > 0 || verifying > 0 || failVerif > 0) {
            releaseActivity = Optional.of(String.format("tagged=%d, verifying=%d, failed=%d", tagged, verifying, failVerif));
        }

        Optional<String> versionBumpStatus = Optional.empty();
        long bumpOpened = store.countEvents(EventTypes.RELEASE_BUMP_OPENED, start, end);
        if (bumpOpened > 0) {
            versionBumpStatus = Optional.of("opened=" + bumpOpened);
        }

        return new Templates.DailyReportData(
                date,
                stageMode,
                scansCompleted,
                scansStarted,
                triageAccepted,
                triageExcluded,
                triageSecurity,
                duplicateBugCommits,
                jobsStarted,
                jobsSucceeded,
                jobsFailed,
                jobsLost,
                jobsInterrupted,
                jobsCancelled,
                containerCrashes,
                oomKills,
                limitReached,
                prsOpened,
                prsMerged,
                prsClosed,
                ciRetriggers,
                ciUnrelated,
                tokensUsed,
                costUsed,
                turnsUsed,
                queued.size(),
                running.size(),
                inFlightCandidates,
                releaseActivity,
                versionBumpStatus,
                stagedCandidates,
                stageBlockedOperations,
                ciAssessmentReport(start, end));
    }

    /**
     * The CI assessment part of the report: {@code ci_assessed} by outcome and confidence, the waivers granted and, for
     * each PR merged that day that carried one, the waived job names, the waivers refused with the failing condition,
     * and the {@code ci_assess_unavailable} events (architecture 12, 8.3.1).
     */
    private Templates.CiAssessmentReport ciAssessmentReport(Instant start, Instant end) {
        SortedMap<String, Integer> assessed = new TreeMap<>();
        for (Event event : store.eventsBetween(EventTypes.CI_ASSESSED, start, end)) {
            JsonNode node = detail(event);
            String outcome = node.path("outcome").asText("");
            String confidence = node.path("confidence").asText("");
            assessed.merge(confidence.isEmpty() ? outcome : outcome + ", " + confidence, 1, Integer::sum);
        }

        int granted = (int) store.countEvents(EventTypes.CI_WAIVER_GRANTED, start, end);

        List<Templates.WaiverRefusal> refusals = new ArrayList<>();
        for (Event event : store.eventsBetween(EventTypes.CI_WAIVER_REFUSED, start, end)) {
            JsonNode node = detail(event);
            refusals.add(new Templates.WaiverRefusal(node.path("pr_number").asInt(0), node.path("condition").asText("")));
        }

        // a merged PR carried a waiver when its latest head, the one that merged, has a waiver recorded
        List<Templates.MergedWaiver> mergedWaivers = new ArrayList<>();
        for (Event event : store.eventsBetween(EventTypes.PR_MERGED, start, end)) {
            Optional<Candidate> candidate = event.bugId().flatMap(store::candidate);
            if (candidate.isEmpty() || candidate.get().prNumber().isEmpty()) {
                continue;
            }
            int pr = candidate.get().prNumber().getAsInt();
            store.ciRunsOf(pr).stream()
                    .findFirst()
                    .filter(run -> run.waiverJobId().isPresent() && run.waivedJobsJson().isPresent())
                    .ifPresent(run -> mergedWaivers.add(new Templates.MergedWaiver(pr, jobNames(run.waivedJobsJson().get()))));
        }

        int unavailable = (int) store.countEvents(EventTypes.CI_ASSESS_UNAVAILABLE, start, end);
        return new Templates.CiAssessmentReport(assessed, granted, mergedWaivers, refusals, unavailable);
    }

    private static JsonNode detail(Event event) {
        try {
            return event.detailJson().isPresent() ? JSON.readTree(event.detailJson().get()) : JSON.missingNode();
        } catch (Exception e) {
            return JSON.missingNode();
        }
    }

    private static List<String> jobNames(String json) {
        List<String> names = new ArrayList<>();
        try {
            JSON.readTree(json).forEach(name -> names.add(name.asText()));
        } catch (Exception ignored) {
            // an unreadable list names no job
        }
        return names;
    }

    /**
     * Computes the report of the UTC day {@code date} and posts it as a comment on that day's daily scan issue
     * (architecture 12). A day without a scan issue gets an issue of its own. A GitHub failure propagates, so the
     * caller retries.
     */
    public Templates.DailyReportData generateAndPublish(OpContext ctx, LocalDate date) {
        Templates.DailyReportData data = computeReportData(date);
        String body = Templates.dailyReportBody(data);

        Optional<IssueSnapshot> scanIssue = gateway.findIssueByTitle(Templates.dailyScanTitle(date, data.stageMode()));
        if (scanIssue.isPresent()) {
            int number = scanIssue.get().number();
            gateway.ensureComment(ctx, number, "daily_report:" + date, body);
            LOG.infof("Daily report posted as comment on issue #%d", number);
            return data;
        }

        String title = Templates.dailyReportTitle(date, data.stageMode());
        Created<IssueSnapshot> created = gateway.ensureIssueByTitle(ctx, title, body, Set.of());
        LOG.infof("Daily report issue created: #%d", created.value().number());
        return data;
    }
}
