package jchaos.scan;

import io.quarkus.scheduler.Scheduled;
import io.quarkus.scheduler.Scheduled.ConcurrentExecution;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jchaos.config.JchaosConfig;
import jchaos.config.Mode;
import jchaos.git.MirrorManager;
import jchaos.git.UpstreamCommit;
import jchaos.model.JobKind;
import jchaos.model.Ulid;
import jchaos.pr.Janitor;
import jchaos.store.Durability;
import jchaos.store.EventTypes;
import jchaos.store.InsertJobResult;
import jchaos.store.NewCandidate;
import jchaos.store.NewEvent;
import jchaos.store.NewJob;
import jchaos.store.StateStore;
import jchaos.store.SyncKeys;
import org.jboss.logging.Logger;

/**
 * Owns package {@code jchaos.scan} (architecture 6).
 * Fetches the upstream JDK mirror, enumerates first-parent commits, parses 7-digit JBS bug IDs,
 * deduplicates, inserts candidates and queues triage jobs (Trigger T1).
 */
@ApplicationScoped
public class DailyScheduler {

    private static final Logger LOG = Logger.getLogger(DailyScheduler.class);
    private static final Pattern BUG_ID_PATTERN = Pattern.compile("^(\\d{7}):\\s*(.*)$");

    @Inject
    JchaosConfig config;

    @Inject
    StateStore store;

    @Inject
    MirrorManager mirrorManager;

    @Inject
    Clock clock;

    @Inject
    Janitor janitor;

    /**
     * Daily scan run scheduled according to {@code jchaos.scan.cron} expression.
     */
    @Scheduled(cron = "{jchaos.scan.cron}", concurrentExecution = ConcurrentExecution.SKIP)
    public void scheduledScan() {
        LOG.info("Running scheduled daily scan");
        scanNow();
    }

    /**
     * Catch-up check: runs on startup if {@code last_scan_at} was > 24 hours ago or never.
     */
    public synchronized void catchUpIfNeeded() {
        if (catchUpDue()) {
            scanNow();
        } else {
            LOG.info("Daily scan is up-to-date. No catch-up required.");
        }
    }

    /**
     * Whether {@code last_scan_at} is missing, unreadable, or more than 24 hours ago, for example because the host
     * was suspended over the scheduled run.
     */
    public boolean catchUpDue() {
        Optional<String> lastScanAtOpt = store.syncState("last_scan_at");
        if (lastScanAtOpt.isEmpty()) {
            LOG.info("No last_scan_at found in sync_state. Catch-up scan required.");
            return true;
        }
        try {
            Instant lastScan = Instant.parse(lastScanAtOpt.get());
            Instant now = Instant.now(clock);
            if (now.isAfter(lastScan.plus(Duration.ofHours(24)))) {
                LOG.infof("Last scan was at %s, which is more than 24 hours ago. Catch-up scan required.", lastScan);
                return true;
            }
        } catch (Exception e) {
            LOG.error("Failed to parse last_scan_at, forcing catch-up scan", e);
            return true;
        }
        return false;
    }

    /**
     * Performs the scan immediately (on-demand scan). In production mode the stale-PR janitor runs after a scan
     * that completed (architecture 8.4).
     */
    public synchronized void scanNow() {
        if (scan() && janitor != null && config.mode() == Mode.PRODUCTION) {
            try {
                janitor.runJanitorPass();
            } catch (Exception e) {
                LOG.warn("Janitor pass after the daily scan failed", e);
            }
        }
    }

    /** @return whether the scan completed, including the case that upstream had no new commits */
    private boolean scan() {
        LOG.info("Starting upstream JDK scan...");

        // 1. Fetch upstream-jdk (outside write transaction to hold mirror lock only, not state database writer)
        try {
            LOG.debugf("scan: fetching the upstream JDK mirror");
            mirrorManager.fetchUpstream();
        } catch (Exception e) {
            LOG.error("Failed to fetch upstream JDK mirror", e);
            recordScanFailure();
            return false;
        }

        // 2. Resolve new tip
        Optional<String> newTipOpt = mirrorManager.resolve(MirrorManager.UPSTREAM_MASTER);
        if (newTipOpt.isEmpty()) {
            LOG.error("Could not resolve upstream master tip: refs/remotes/upstream-jdk/master");
            recordScanFailure();
            return false;
        }
        String newTip = newTipOpt.get();

        // 3. Read stored state to compute delta range (using concurrent read connections)
        Optional<String> storedTipOpt = store.syncState("upstream_jdk_tip");
        Optional<String> scanSinceOpt = store.syncState(SyncKeys.SCAN_SINCE);

        LocalDate scanSinceDate;
        boolean isFirstScan = storedTipOpt.isEmpty();

        if (scanSinceOpt.isPresent()) {
            scanSinceDate = LocalDate.parse(scanSinceOpt.get());
        } else {
            scanSinceDate = config.scan().since().orElseGet(() -> LocalDate.now(clock).minusDays(30));
        }

        List<UpstreamCommit> commits;
        boolean isFallback = false;

        if (isFirstScan) {
            Instant sinceInstant = scanSinceDate.atStartOfDay(ZoneOffset.UTC).toInstant();
            commits = mirrorManager.commitsSince(sinceInstant, newTip);
        } else {
            String storedTip = storedTipOpt.get();
            if (storedTip.equals(newTip)) {
                LOG.info("Upstream JDK mirror is already up to date. No new commits.");
                store.run(Durability.NORMAL, writer -> {
                    String nowStr = Instant.now(clock).toString();
                    writer.putSyncState("last_scan_at", nowStr);
                    writer.putSyncState(SyncKeys.LAST_SCAN_OK, nowStr);
                    writer.removeSyncState(SyncKeys.SCAN_FAILED_SINCE);
                });
                return true;
            }

            boolean isAncestor = mirrorManager.isAncestor(storedTip, newTip);
            if (isAncestor) {
                commits = mirrorManager.commitsBetween(Optional.of(storedTip), newTip);
            } else {
                LOG.warnf("Stored tip %s is not an ancestor of new tip %s. Triggering force-push fallback.", storedTip, newTip);
                isFallback = true;
                Instant sinceInstant = scanSinceDate.atStartOfDay(ZoneOffset.UTC).toInstant();
                commits = mirrorManager.commitsSince(sinceInstant, newTip);
            }
        }
        LOG.debugf("scan: %d commit(s) to examine up to %s (first scan: %s, force-push fallback: %s)",
                commits.size(), newTip, isFirstScan, isFallback);

        // 4. Run write transaction to commit all discoveries atomically
        final boolean fallbackMode = isFallback;
        final LocalDate finalScanSinceDate = scanSinceDate;

        store.write(Durability.FULL, writer -> {
            String nowStr = Instant.now(clock).toString();
            writer.putSyncState(SyncKeys.LAST_SCAN_STARTED, nowStr);

            writer.appendEvent(new NewEvent(
                    EventTypes.SCAN_STARTED,
                    Optional.empty(),
                    Optional.empty(),
                    Map.of("since", finalScanSinceDate.toString(), "tip", newTip)
            ));

            if (isFirstScan) {
                writer.putSyncState(SyncKeys.SCAN_SINCE, finalScanSinceDate.toString());
            }

            if (fallbackMode) {
                writer.appendEvent(new NewEvent(
                        EventTypes.ALERT_RAISED,
                        Optional.empty(),
                        Optional.empty(),
                        Map.of("rule", "force_push_detected", "message", "Stored tip not an ancestor of new tip. Falling back to committer date.")
                ));
            }

            int totalCommits = commits.size();
            int newCandidatesCount = 0;
            int skippedNoIdCount = 0;
            int duplicateCount = 0;

            Ulid ulid = new Ulid(clock);

            for (UpstreamCommit commit : commits) {
                Matcher matcher = BUG_ID_PATTERN.matcher(commit.subject());
                if (!matcher.matches()) {
                    skippedNoIdCount++;
                    continue;
                }

                String jbsId = matcher.group(1);
                String bugId = "JDK-" + jbsId;
                String title = matcher.group(2);
                if (title == null || title.isBlank()) {
                    title = commit.subject();
                }

                boolean exists = writer.candidate(bugId).isPresent();
                if (exists) {
                    duplicateCount++;
                    if (!fallbackMode) {
                        writer.appendEvent(new NewEvent(
                                EventTypes.DUPLICATE_BUG_COMMIT,
                                Optional.of(bugId),
                                Optional.empty(),
                                Map.of(
                                        "bug_id", bugId,
                                        "commit", commit.sha(),
                                        "subject", commit.subject()
                                )
                        ));
                    }
                    continue;
                }

                // Insert new candidate
                NewCandidate newCandidate = new NewCandidate(bugId, title, commit.sha());
                boolean inserted = writer.insertCandidate(newCandidate);
                if (inserted) {
                    newCandidatesCount++;
                    writer.appendEvent(new NewEvent(
                            EventTypes.CANDIDATE_CREATED,
                            Optional.of(bugId),
                            Optional.empty(),
                            Map.of("upstream_commit", commit.sha(), "source", "scan")
                    ));

                    // Trigger T1: Create triage job
                    String jobId = ulid.next();
                    NewJob newJob = new NewJob(jobId, bugId, JobKind.TRIAGE, bugId + commit.sha());
                    InsertJobResult jobResult = writer.insertJob(newJob);
                    if (jobResult == InsertJobResult.INSERTED) {
                        writer.appendEvent(new NewEvent(
                                EventTypes.JOB_QUEUED,
                                Optional.of(bugId),
                                Optional.of(jobId),
                                Map.of("kind", JobKind.TRIAGE.wire(), "attempt", 1)
                        ));
                    }
                }
            }

            // Update sync state values
            writer.putSyncState("upstream_jdk_tip", newTip);
            writer.putSyncState(SyncKeys.UPSTREAM_TIP, newTip);
            writer.putSyncState("last_scan_at", nowStr);
            writer.putSyncState(SyncKeys.LAST_SCAN_OK, nowStr);
            writer.removeSyncState(SyncKeys.SCAN_FAILED_SINCE);

            writer.appendEvent(new NewEvent(
                    EventTypes.SCAN_COMPLETED,
                    Optional.empty(),
                    Optional.empty(),
                    Map.of(
                            "since", finalScanSinceDate.toString(),
                            "tip", newTip,
                            "commits", totalCommits,
                            "new_candidates", newCandidatesCount,
                            "skipped", skippedNoIdCount,
                            "duplicates", duplicateCount
                    )
            ));

            LOG.infof("Upstream scan completed: total=%d, new_candidates=%d, skipped=%d, duplicates=%d",
                    totalCommits, newCandidatesCount, skippedNoIdCount, duplicateCount);

            return null;
        });
        return true;
    }

    private void recordScanFailure() {
        if (store.syncState(SyncKeys.SCAN_FAILED_SINCE).isEmpty()) {
            store.run(Durability.NORMAL, writer -> {
                writer.putSyncState(SyncKeys.SCAN_FAILED_SINCE, Instant.now(clock).toString());
            });
        }
    }
}
