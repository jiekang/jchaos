package jchaos.publish;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.scheduler.Scheduled;
import io.quarkus.scheduler.Scheduled.ConcurrentExecution;
import io.quarkus.scheduler.SkippedExecution;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import jchaos.config.JchaosConfig;
import jchaos.config.Mode;
import jchaos.github.GitHubGateway;
import jchaos.github.IssueUpdate;
import jchaos.github.Labels;
import jchaos.github.OpContext;
import jchaos.github.RateLimitedException;
import jchaos.model.CandidateStatus;
import jchaos.model.TriageVerdict;
import jchaos.ops.DailyReportGenerator;
import jchaos.release.Schedule;
import jchaos.release.ScheduledRelease;
import jchaos.store.Candidate;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.NewEvent;
import jchaos.store.StateReader;
import jchaos.store.StateStore;
import jchaos.store.SyncKeys;
import org.jboss.logging.Logger;

/**
 * The only code that publishes to GitHub what SQLite holds (architecture 4.4.1): the label bootstrap and the control
 * issue, the candidate issues with their labels, bodies and open or closed state, the daily scan summary, and the daily
 * report. A reconciler: every pass compares SQLite with what was last published and calls GitHub for the difference
 * only, so a crash at any point is repaired by the next pass (SQLite row first, GitHub second, signature last).
 *
 * <p>Runs on its own tick, independent of the watcher, so a GitHub outage cannot stall the watch cycle. A pass in which
 * every GitHub call failed is an outage: it is recorded once ({@code github_unreachable_since} and a
 * {@code github_unreachable} event) and cleared by the first pass with a successful call. The alert rule reads it.
 */
@ApplicationScoped
public class PublicationLoop {

    private static final Logger LOG = Logger.getLogger(PublicationLoop.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** A pass stops after this many consecutive failed calls, so a dead GitHub costs a few timeouts, not hundreds. */
    static final int MAX_CONSECUTIVE_FAILURES = 3;

    /** The most event lines one pass posts as progress comments, so a long backlog is spread over several passes. */
    static final int MAX_PROGRESS_NOTES = 50;

    /** The scheduler identity of {@link #scheduledTick()}, to tell its skipped executions from those of other jobs. */
    static final String TICK_IDENTITY = "publication-loop";

    private final Publisher publisher;
    private final GitHubGateway gateway;
    private final StateStore store;
    private final LabelMirror labelMirror;
    private final DailyReportGenerator reports;
    private final JchaosConfig config;
    private final Clock clock;

    private boolean bootstrapped;
    private Instant reportedRateLimit = Instant.EPOCH;
    /** When the running pass started, or null between passes. Read without the lock by {@link #onSkippedTick}. */
    private volatile Instant passStartedAt;

    @Inject
    public PublicationLoop(
            Publisher publisher,
            GitHubGateway gateway,
            StateStore store,
            LabelMirror labelMirror,
            DailyReportGenerator reports,
            JchaosConfig config,
            Clock clock) {
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.gateway = Objects.requireNonNull(gateway, "gateway");
        this.store = Objects.requireNonNull(store, "store");
        this.labelMirror = Objects.requireNonNull(labelMirror, "labelMirror");
        this.reports = Objects.requireNonNull(reports, "reports");
        this.config = Objects.requireNonNull(config, "config");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Scheduled(identity = TICK_IDENTITY, every = "{jchaos.watch.interval}", concurrentExecution = ConcurrentExecution.SKIP)
    void scheduledTick() {
        tick();
    }

    /**
     * The scheduler skips a tick while the previous pass is still running. Make that visible: one WARN line per skipped
     * tick, with the time the running pass has taken, so a pass longer than {@code jchaos.watch.interval} shows up.
     * Takes no lock, because the running pass holds it.
     */
    void onSkippedTick(@Observes SkippedExecution skipped) {
        if (TICK_IDENTITY.equals(skipped.triggerId)) {
            warnTickSkipped();
        }
    }

    void warnTickSkipped() {
        Instant started = passStartedAt;
        if (started == null) {
            LOG.warn("publication tick skipped, the previous pass is still running");
        } else {
            LOG.warnf(
                    "publication tick skipped, the previous pass is still running (%d s so far)",
                    Duration.between(started, clock.instant()).toSeconds());
        }
    }

    /**
     * The startup bootstrap (architecture 4.3): every missing label and the control issue. A failure is logged and
     * does not stop the start; {@link #tick()} repeats it until it succeeds.
     *
     * @return whether the bootstrap is done
     */
    public synchronized boolean bootstrap() {
        try {
            bootstrapOrThrow();
        } catch (RuntimeException e) {
            LOG.warnf(e, "label bootstrap and control issue failed (%s), the publication loop will retry", e.getClass().getSimpleName());
        }
        return bootstrapped;
    }

    /** One publication pass. */
    public synchronized void tick() {
        Pass pass = new Pass();
        passStartedAt = clock.instant();
        LOG.debugf("publication: pass started (bootstrapped: %s)", bootstrapped);
        try {
            if (!bootstrapped) {
                pass.call("bootstrap", this::bootstrapOrThrow);
            }
            if (bootstrapped) {
                publishCandidates(pass);
                publishDailySummary(pass);
                publishDailyReport(pass);
                publishProgress(pass);
            }
        } catch (RuntimeException e) {
            LOG.errorf(e, "publication pass failed (%s)", e.getClass().getSimpleName());
        } finally {
            passStartedAt = null;
        }
        LOG.debugf("publication: pass finished, %d GitHub step(s) attempted, %d succeeded, %d consecutive failure(s)%s",
                pass.attempts, pass.successes, pass.consecutiveFailures,
                pass.rateLimitedUntil == null ? "" : ", rate limited until " + pass.rateLimitedUntil);
        recordOutcome(pass);
    }

    private void bootstrapOrThrow() {
        LOG.debugf("publication: bootstrapping the labels and the control issue");
        Set<String> existing = gateway.labels();
        for (String label : Labels.ALL) {
            if (!existing.contains(label)) {
                gateway.ensureLabel(OpContext.none(), label);
            }
        }
        publisher.ensureControlIssue(OpContext.none());
        bootstrapped = true;
    }

    // ---- candidates

    private void publishCandidates(Pass pass) {
        for (Candidate candidate : store.candidatesByStatus(EnumSet.allOf(CandidateStatus.class))) {
            if (pass.stopped()) {
                return;
            }
            String key = SyncKeys.published(candidate.bugId());
            String signature = signature(candidate);
            if (store.syncState(key).filter(signature::equals).isPresent()) {
                continue;
            }
            boolean done = pass.call(
                    "candidate " + candidate.bugId(),
                    () -> publisher.syncCandidate(OpContext.bug(candidate.bugId()), candidate));
            if (done) {
                store.run(Durability.NORMAL, writer -> writer.putSyncState(key, signature));
            }
        }
    }

    /** A digest of everything the loop publishes for the candidate: title, body, labels, and open or closed state. */
    String signature(Candidate candidate) {
        return signature(candidate, labelMirror.computeLabels(candidate));
    }

    /**
     * Whether the loop still has to publish a change of the candidate: it published the issue before
     * ({@code published:<bug_id>} exists) and what it published differs from the candidate now. The ledger watcher does
     * not compare the labels of such an issue, because the loop is about to set them.
     */
    public static boolean publicationPending(StateReader store, Candidate candidate) {
        return store.syncState(SyncKeys.published(candidate.bugId()))
                .filter(published -> !published.equals(signature(candidate, LabelMirror.labelsFor(candidate))))
                .isPresent();
    }

    private static String signature(Candidate candidate, Set<String> labels) {
        StringBuilder text = new StringBuilder();
        text.append(Templates.candidateIssueTitle(candidate.bugId(), candidate.title())).append('\n');
        text.append(Templates.candidateIssueBody(candidate)).append('\n');
        text.append(new TreeSet<>(labels)).append('\n');
        text.append(candidate.status().isTerminal());
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is part of every Java runtime", e);
        }
    }

    // ---- daily scan summary

    private void publishDailySummary(Pass pass) {
        long summarised = store.syncState(SyncKeys.SUMMARISED_SCAN).map(Long::parseLong).orElse(0L);
        Event latest = null;
        while (true) {
            List<Event> page = store.eventsByType(EventTypes.SCAN_COMPLETED, summarised, 500);
            if (!page.isEmpty()) {
                latest = page.get(page.size() - 1);
                summarised = latest.id();
            }
            if (page.size() < 500) {
                break;
            }
        }
        if (latest == null || pass.stopped()) {
            return;
        }
        LOG.debugf("publication: summarising the scan of event %d", latest.id());
        Event scan = latest;
        LocalDate date = scan.ts().atZone(ZoneOffset.UTC).toLocalDate();
        Templates.DailyScanData data = dailyScanData(scan, date);
        Optional<Integer> previousDailyIssue = store.syncState(SyncKeys.DAILY_ISSUE).map(Integer::parseInt);
        boolean done = pass.call("daily scan summary", () -> publisher.publishDailyScanSummary(OpContext.none(), data));
        if (done) {
            store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.SUMMARISED_SCAN, String.valueOf(scan.id())));
            closePreviousDailySummaries(pass, date, previousDailyIssue);
        }
    }

    private void closePreviousDailySummaries(Pass pass, LocalDate currentDate, Optional<Integer> previousDailyIssue) {
        previousDailyIssue.ifPresent(oldNumber -> {
            if (pass.stopped()) {
                return;
            }
            pass.call("close previous daily issue #" + oldNumber, () -> {
                gateway.issue(oldNumber).ifPresent(oldIssue -> {
                    String currentTitle = Templates.dailyScanTitle(currentDate, config.mode() == Mode.STAGE);
                    if (oldIssue.open() && !oldIssue.title().equals(currentTitle)) {
                        LOG.debugf("publication: closing previous daily issue #%d (%s)", oldIssue.number(), oldIssue.title());
                        gateway.updateIssue(OpContext.none(), oldIssue.number(), IssueUpdate.close(IssueUpdate.Reason.COMPLETED));
                    }
                });
            });
        });

        long afterId = 0;
        Set<LocalDate> pastDates = new HashSet<>();
        while (true) {
            List<Event> events = store.eventsByType(EventTypes.SCAN_COMPLETED, afterId, 500);
            if (events.isEmpty()) {
                break;
            }
            for (Event e : events) {
                LocalDate d = e.ts().atZone(ZoneOffset.UTC).toLocalDate();
                if (d.isBefore(currentDate)) {
                    pastDates.add(d);
                }
                afterId = e.id();
            }
            if (events.size() < 500) {
                break;
            }
        }

        for (LocalDate pastDate : pastDates) {
            if (pass.stopped()) {
                return;
            }
            for (boolean stageMode : List.of(true, false)) {
                String scanTitle = Templates.dailyScanTitle(pastDate, stageMode);
                pass.call("close old daily scan summary " + pastDate, () -> {
                    gateway.findIssueByTitle(scanTitle).ifPresent(oldIssue -> {
                        if (oldIssue.open()) {
                            LOG.debugf("publication: closing old daily scan summary issue #%d (%s)", oldIssue.number(), scanTitle);
                            gateway.updateIssue(OpContext.none(), oldIssue.number(), IssueUpdate.close(IssueUpdate.Reason.COMPLETED));
                        }
                    });
                });
                String reportTitle = Templates.dailyReportTitle(pastDate, stageMode);
                pass.call("close old daily report " + pastDate, () -> {
                    gateway.findIssueByTitle(reportTitle).ifPresent(oldIssue -> {
                        if (oldIssue.open()) {
                            LOG.debugf("publication: closing old daily report issue #%d (%s)", oldIssue.number(), reportTitle);
                            gateway.updateIssue(OpContext.none(), oldIssue.number(), IssueUpdate.close(IssueUpdate.Reason.COMPLETED));
                        }
                    });
                });
            }
        }
    }

    /** The summary of one scan: the counts of the scan, and the candidates created on its UTC date. */
    private Templates.DailyScanData dailyScanData(Event scan, LocalDate date) {
        JsonNode detail = detail(scan);
        List<Candidate> ofTheDay = store.candidatesByStatus(EnumSet.allOf(CandidateStatus.class)).stream()
                .filter(c -> c.createdAt().atZone(ZoneOffset.UTC).toLocalDate().equals(date))
                .toList();
        Instant dayStart = date.atStartOfDay(ZoneOffset.UTC).toInstant();
        Optional<ScheduledRelease> nextRelease = nextRelease(date);
        return new Templates.DailyScanData(
                date,
                config.mode() == Mode.STAGE,
                detail.path("commits").asInt(),
                items(ofTheDay, c -> c.triageVerdict().filter(v -> v == TriageVerdict.ACCEPT).isPresent()),
                items(ofTheDay, c -> c.triageVerdict().filter(v -> v == TriageVerdict.EXCLUDE).isPresent()),
                items(ofTheDay, c -> c.triageVerdict().isEmpty()),
                detail.path("skipped").asInt(),
                detail.path("duplicates").asInt(),
                (int) ofTheDay.stream().filter(Candidate::security).count(),
                (int) ofTheDay.stream().filter(c -> c.status() == CandidateStatus.STAGED).count(),
                (int) store.countEvents(EventTypes.STAGE_BLOCKED, dayStart, dayStart.plusSeconds(86_400)),
                nextRelease.map(ScheduledRelease::tag),
                nextRelease.map(ScheduledRelease::date));
    }

    /** The first schedule entry without a {@code release:<tag>} record that is dated on or after {@code date} (as T13). */
    private Optional<ScheduledRelease> nextRelease(LocalDate date) {
        return Schedule.of(config.release().schedule(), config.repo().tagPrefix().orElse(""), config.scan().since())
                .entries().stream()
                .filter(entry -> store.syncState(SyncKeys.release(entry.tag())).isEmpty())
                .filter(entry -> !entry.date().isBefore(date))
                .findFirst();
    }

    private static List<Templates.DailyScanData.CandidateItem> items(
            List<Candidate> candidates, java.util.function.Predicate<Candidate> filter) {
        return candidates.stream()
                .filter(filter)
                .map(c -> new Templates.DailyScanData.CandidateItem(c.bugId(), c.title(), c.security()))
                .toList();
    }

    private static JsonNode detail(Event event) {
        try {
            return JSON.readTree(event.detailJson().orElse("{}"));
        } catch (java.io.IOException e) {
            return JSON.createObjectNode();
        }
    }

    // ---- daily report

    private void publishDailyReport(Pass pass) {
        LocalDate yesterday = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).minusDays(1);
        Optional<String> last = store.syncState(SyncKeys.LAST_REPORT_DATE);
        if (last.isEmpty()) {
            // first pass ever: nothing happened before, the first report is the one of the day this pass runs on
            store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.LAST_REPORT_DATE, yesterday.toString()));
            return;
        }
        if (pass.stopped() || !LocalDate.parse(last.get()).isBefore(yesterday)) {
            return;
        }
        LOG.debugf("publication: the daily report of %s is due (last published %s)", yesterday, last.get());
        boolean done = pass.call("daily report " + yesterday, () -> reports.generateAndPublish(OpContext.none(), yesterday));
        if (done) {
            store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.LAST_REPORT_DATE, yesterday.toString()));
        }
    }

    // ---- progress comments

    /**
     * Posts the events since the cursor as timeline comments on the candidate issues and PRs. The cursor moves only
     * after every comment of the batch is posted, and a comment's dedupe key is the id of its last event, so a retry
     * of the same batch never duplicates a comment.
     */
    private void publishProgress(Pass pass) {
        Optional<String> recorded = store.syncState(SyncKeys.PROGRESS_CURSOR);
        if (recorded.isEmpty()) {
            // first pass with progress comments: the history before it is not posted, only what happens from now on
            store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.PROGRESS_CURSOR, String.valueOf(store.lastEventId())));
            return;
        }
        long cursor = Long.parseLong(recorded.get());
        ProgressNotes.Batch batch = new ProgressNotes(store).collect(cursor, MAX_PROGRESS_NOTES);
        LOG.debugf("publication: %d progress comment(s) to post after event %d", batch.postings().size(), cursor);
        for (var target : batch.postings().entrySet()) {
            int number = target.getKey();
            ProgressNotes.Posting posting = target.getValue();
            boolean done = pass.call(
                    "progress of #" + number,
                    () -> gateway.ensureComment(
                            OpContext.none(),
                            number,
                            "progress:" + posting.lastEventId(),
                            Templates.progressComment(posting.lines())));
            if (!done) {
                return;
            }
        }
        if (batch.cursor() > cursor) {
            store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.PROGRESS_CURSOR, String.valueOf(batch.cursor())));
        }
    }

    // ---- outage bookkeeping

    private void recordOutcome(Pass pass) {
        Instant now = clock.instant();
        if (pass.rateLimitedUntil != null && pass.rateLimitedUntil.isAfter(reportedRateLimit)) {
            reportedRateLimit = pass.rateLimitedUntil;
            Instant resetAt = pass.rateLimitedUntil;
            store.appendEvent(NewEvent.of(EventTypes.RATE_LIMITED).with("reset_at", resetAt.toString()));
        }
        Optional<String> since = store.syncState(SyncKeys.GITHUB_UNREACHABLE_SINCE);
        if (pass.attempts > 0 && pass.successes == 0 && pass.rateLimitedUntil == null) {
            if (since.isEmpty()) {
                store.run(Durability.NORMAL, writer -> {
                    writer.putSyncState(SyncKeys.GITHUB_UNREACHABLE_SINCE, now.toString());
                    writer.appendEvent(NewEvent.of(EventTypes.GITHUB_UNREACHABLE).with("since", now.toString()));
                });
            }
        } else if (pass.successes > 0 && since.isPresent()) {
            store.run(Durability.NORMAL, writer -> writer.removeSyncState(SyncKeys.GITHUB_UNREACHABLE_SINCE));
        }
    }

    /** The calls of one pass and what became of them. */
    private static final class Pass {
        int attempts;
        int successes;
        int consecutiveFailures;
        Instant rateLimitedUntil;

        /** The pass stops on three failures in a row, and as soon as GitHub's rate limit is in force. */
        boolean stopped() {
            return consecutiveFailures >= MAX_CONSECUTIVE_FAILURES || rateLimitedUntil != null;
        }

        /** Runs one GitHub step. A failure is logged and counted, never thrown. */
        boolean call(String what, Runnable step) {
            if (stopped()) {
                return false;
            }
            attempts++;
            LOG.debugf("publication: publishing %s", what);
            try {
                step.run();
                successes++;
                consecutiveFailures = 0;
                LOG.debugf("publication: published %s", what);
                return true;
            } catch (RateLimitedException e) {
                attempts--;
                rateLimitedUntil = e.resetAt();
                LOG.warnf("GitHub rate limit in force until %s, stopping the publication pass", e.resetAt());
                return false;
            } catch (RuntimeException e) {
                consecutiveFailures++;
                LOG.warnf(e, "publication of %s failed (%s), the next pass retries", what, e.getClass().getSimpleName());
                return false;
            }
        }
    }
}
