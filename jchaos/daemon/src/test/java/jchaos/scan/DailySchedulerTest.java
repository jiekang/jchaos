package jchaos.scan;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import jchaos.config.JchaosConfig;
import jchaos.fakes.GitFixture;
import jchaos.fakes.MutableClock;
import jchaos.fakes.TestConfig;
import jchaos.git.DefaultProcessRunner;
import jchaos.git.GitCommand;
import jchaos.git.GitMirrorManager;
import jchaos.git.MirrorLock;
import jchaos.store.Candidate;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.SqliteStateStore;
import jchaos.store.SyncKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DailySchedulerTest {

    @TempDir
    Path tmp;

    Path home;
    Path origin;
    Path upstream;
    GitMirrorManager mirrorManager;
    SqliteStateStore store;
    MutableClock clock;
    DailyScheduler scheduler;
    JchaosConfig config;

    @BeforeEach
    void setUp() throws IOException {
        GitFixture.assumeGit();

        home = tmp.resolve("home");
        Files.createDirectories(home);

        // Setup upstream bare repo with master pointing to an initial commit
        Path upstreamSrc = tmp.resolve("upstream-src");
        Files.createDirectories(upstreamSrc);
        GitFixture.git(upstreamSrc, "init", "--quiet", "--initial-branch=master");
        GitFixture.write(upstreamSrc, "src/Main.java", "class Main {}\n");
        GitFixture.write(upstreamSrc, "make/autoconf/version-numbers", "DEFAULT_VERSION_UPDATE=33\n");
        GitFixture.git(upstreamSrc, "add", "-A");

        Instant baseTime = Instant.parse("2026-11-01T12:00:00Z");
        commit(upstreamSrc, "initial", baseTime);

        upstream = tmp.resolve("upstream.git");
        GitFixture.git(tmp, "clone", "--quiet", "--bare", upstreamSrc.toString(), upstream.toString());

        // Dummy origin bare repo
        Path originSrc = tmp.resolve("origin-src");
        Files.createDirectories(originSrc);
        GitFixture.git(originSrc, "init", "--quiet", "--initial-branch=master");
        GitFixture.write(originSrc, "src/Main.java", "class Main {}\n");
        GitFixture.git(originSrc, "add", "-A");
        commit(originSrc, "initial-origin", baseTime);
        origin = tmp.resolve("origin.git");
        GitFixture.git(tmp, "clone", "--quiet", "--bare", originSrc.toString(), origin.toString());

        clock = new MutableClock(Instant.parse("2026-12-01T12:00:00Z"));
        store = SqliteStateStore.open(home.resolve("state.db"), clock);

        Map<String, String> configOverrides = Map.of(
                "jchaos.scan.since", "2026-11-15"
        );
        config = TestConfig.of(home, configOverrides);

        mirrorManager = new GitMirrorManager(
                home,
                "master",
                new GitMirrorManager.Remote(origin.toString(), GitCommand.Protocol.FILE),
                new GitMirrorManager.Remote(upstream.toString(), GitCommand.Protocol.FILE),
                Optional::empty,
                new DefaultProcessRunner(clock),
                new MirrorLock(),
                clock);

        mirrorManager.ensureMirror();
        mirrorManager.fetchOrigin();
        mirrorManager.fetchUpstream();

        scheduler = new DailyScheduler();
        scheduler.config = config;
        scheduler.store = store;
        scheduler.mirrorManager = mirrorManager;
        scheduler.clock = clock;
    }

    private String commit(Path repo, String message, Instant date) {
        String dateStr = date.toString();
        Map<String, String> env = Map.of(
                "GIT_AUTHOR_DATE", dateStr,
                "GIT_COMMITTER_DATE", dateStr,
                "GIT_AUTHOR_NAME", "jchaos",
                "GIT_AUTHOR_EMAIL", "jchaos@users.noreply.github.com",
                "GIT_COMMITTER_NAME", "jchaos",
                "GIT_COMMITTER_EMAIL", "jchaos@users.noreply.github.com"
        );
        GitFixture.run(repo, env, "commit", "--allow-empty", "--quiet", "-m", message);
        return GitFixture.git(repo, "rev-parse", "HEAD").strip();
    }

    private void pushUpstream(Path upstreamSrc) {
        GitFixture.git(upstreamSrc, "push", "--force", upstream.toString(), "master");
    }

    @Test
    void testFirstScanSinceAndTriageJobQueuing() throws IOException {
        Path upstreamSrc = tmp.resolve("upstream-src");

        // Commit 1: before scan.since (2026-11-10)
        commit(upstreamSrc, "8000001: Too old", Instant.parse("2026-11-10T12:00:00Z"));
        // Commit 2: after scan.since (2026-11-20)
        commit(upstreamSrc, "8000002: New fix", Instant.parse("2026-11-20T12:00:00Z"));
        // Commit 3: multi-line and after scan.since (2026-11-25)
        commit(upstreamSrc, "8000003: Multi-line fix\n\nSome explanation here", Instant.parse("2026-11-25T12:00:00Z"));

        pushUpstream(upstreamSrc);

        // Execute scan
        scheduler.scanNow();

        // Verify candidates
        Optional<Candidate> c1 = store.candidate("JDK-8000001");
        assertThat(c1).isEmpty(); // too old, skipped

        Optional<Candidate> c2 = store.candidate("JDK-8000002");
        assertThat(c2).isPresent();
        assertThat(c2.get().title()).isEqualTo("New fix");
        assertThat(c2.get().status().wire()).isEqualTo("discovered");

        Optional<Candidate> c3 = store.candidate("JDK-8000003");
        assertThat(c3).isPresent();
        assertThat(c3.get().title()).isEqualTo("Multi-line fix");

        // Verify jobs (T1 triggers triage jobs)
        List<Job> c2Jobs = store.jobsOf("JDK-8000002");
        assertThat(c2Jobs).hasSize(1);
        assertThat(c2Jobs.get(0).kind().wire()).isEqualTo("triage");
        assertThat(c2Jobs.get(0).state().name()).isEqualTo("QUEUED");
        assertThat(c2Jobs.get(0).triggerFingerprint()).isEqualTo("JDK-8000002" + c2.get().upstreamCommit());

        // Verify sync_state values
        Optional<String> tip = store.syncState("upstream_jdk_tip");
        assertThat(tip).isPresent();

        Optional<String> scanSince = store.syncState(SyncKeys.SCAN_SINCE);
        assertThat(scanSince).isPresent().hasValue("2026-11-15");

        // Verify events
        List<Event> scanEvents = store.eventsByType(EventTypes.SCAN_COMPLETED, 0, 10);
        assertThat(scanEvents).hasSize(1);
    }

    @Test
    void testIncrementalAndDuplicates() throws IOException {
        Path upstreamSrc = tmp.resolve("upstream-src");

        // Setup initial scan
        commit(upstreamSrc, "8000001: First JBS fix", Instant.parse("2026-11-20T12:00:00Z"));
        pushUpstream(upstreamSrc);
        scheduler.scanNow();

        assertThat(store.candidate("JDK-8000001")).isPresent();
        Optional<String> firstTip = store.syncState("upstream_jdk_tip");
        assertThat(firstTip).isPresent();

        // Add new commits:
        // Commit 2: new bug fix
        commit(upstreamSrc, "8000002: Second JBS fix", Instant.parse("2026-11-21T12:00:00Z"));
        // Commit 3: duplicate bug ID of 8000001
        commit(upstreamSrc, "8000001: Duplicate fix for the same bug", Instant.parse("2026-11-22T12:00:00Z"));
        // Commit 4: skip (no 7-digit bug ID)
        commit(upstreamSrc, "Merge pull request #1 from some-dev", Instant.parse("2026-11-23T12:00:00Z"));

        pushUpstream(upstreamSrc);

        // Execute incremental scan
        scheduler.scanNow();

        assertThat(store.candidate("JDK-8000002")).isPresent();

        // JDK-8000001 upstream commit should remain the FIRST one (Commit 1), not the duplicate one (Commit 3)
        Optional<Candidate> c1 = store.candidate("JDK-8000001");
        assertThat(c1).isPresent();
        assertThat(c1.get().upstreamCommit()).isEqualTo(firstTip.get());

        // Verify duplicate_bug_commit event was recorded
        List<Event> dupEvents = store.eventsByType(EventTypes.DUPLICATE_BUG_COMMIT, 0, 10);
        assertThat(dupEvents).hasSize(1);
        assertThat(dupEvents.get(0).bugId()).hasValue("JDK-8000001");
        assertThat(dupEvents.get(0).detailJson()).isPresent().get().asString().contains("Duplicate fix for the same bug");

        // Verify scan summary stats in scan_completed
        List<Event> scanEvents = store.eventsByType(EventTypes.SCAN_COMPLETED, 0, 10);
        Event lastCompleted = scanEvents.get(scanEvents.size() - 1);
        assertThat(lastCompleted.detailJson()).isPresent();
        String detail = lastCompleted.detailJson().get();
        assertThat(detail).contains("\"commits\":3");
        assertThat(detail).contains("\"new_candidates\":1");
        assertThat(detail).contains("\"skipped\":1");
        assertThat(detail).contains("\"duplicates\":1");
    }

    @Test
    void testNonAncestorFallback() throws IOException {
        Path upstreamSrc = tmp.resolve("upstream-src");

        // Setup initial commits and scan
        commit(upstreamSrc, "8000001: First JBS fix", Instant.parse("2026-11-20T12:00:00Z"));
        pushUpstream(upstreamSrc);
        scheduler.scanNow();

        Optional<String> firstTip = store.syncState("upstream_jdk_tip");
        assertThat(firstTip).isPresent();

        // Force push by resetting master back to initial commit and committing a new different fix
        GitFixture.git(upstreamSrc, "reset", "--hard", "HEAD~1");
        commit(upstreamSrc, "8000003: Rewritten JBS fix", Instant.parse("2026-11-22T12:00:00Z"));
        pushUpstream(upstreamSrc);

        // Execute scan
        scheduler.scanNow();

        // Verify alert_raised event was recorded
        List<Event> alerts = store.eventsByType(EventTypes.ALERT_RAISED, 0, 10);
        assertThat(alerts).hasSize(1);
        assertThat(alerts.get(0).detailJson()).isPresent().get().asString().contains("force_push_detected");

        // Verify candidate for rewritten commit is created
        assertThat(store.candidate("JDK-8000003")).isPresent();

        // Verify the original candidate is kept in candidates table (skipped existing candidate silently)
        assertThat(store.candidate("JDK-8000001")).isPresent();

        List<Event> duplicates = store.eventsByType(EventTypes.DUPLICATE_BUG_COMMIT, 0, 10);
        assertThat(duplicates).isEmpty(); // skipped silently
    }

    @Test
    void testCatchUpIfNeeded() {
        // Initially, last_scan_at is absent -> catch-up should trigger a scan
        scheduler.catchUpIfNeeded();
        Optional<String> lastScan1 = store.syncState("last_scan_at");
        assertThat(lastScan1).isPresent();

        // Update last_scan_at to be exactly 25 hours ago
        store.run(Durability.NORMAL, writer -> {
            Instant hours25Ago = clock.instant().minus(Duration.ofHours(25));
            writer.putSyncState("last_scan_at", hours25Ago.toString());
        });

        // Call catchUpIfNeeded -> should trigger scan and update last_scan_at to current time
        scheduler.catchUpIfNeeded();
        Optional<String> lastScan2 = store.syncState("last_scan_at");
        assertThat(lastScan2).isPresent();
        assertThat(Instant.parse(lastScan2.get())).isEqualTo(clock.instant());

        // Set last_scan_at to 2 hours ago
        store.run(Durability.NORMAL, writer -> {
            Instant hours2Ago = clock.instant().minus(Duration.ofHours(2));
            writer.putSyncState("last_scan_at", hours2Ago.toString());
        });

        // Call catchUpIfNeeded -> should NOT trigger scan
        scheduler.catchUpIfNeeded();
        Optional<String> lastScan3 = store.syncState("last_scan_at");
        assertThat(lastScan3).isPresent();
        assertThat(Instant.parse(lastScan3.get())).isBefore(clock.instant()); // unchanged
    }

    @Test
    void testScanFailureSetsMarkerAndSuccessClearsIt() throws IOException {
        Path upstreamBak = tmp.resolve("upstream-bak");
        Files.move(upstream, upstreamBak);

        try {
            scheduler.scanNow();
            assertThat(store.syncState(SyncKeys.SCAN_FAILED_SINCE)).isPresent();
        } finally {
            Files.move(upstreamBak, upstream);
        }

        // Running scanNow again with upstream restored succeeds (already up to date path)
        scheduler.scanNow();
        assertThat(store.syncState(SyncKeys.SCAN_FAILED_SINCE)).isEmpty();
    }

    @Test
    void testScanResolveFailureSetsMarker() {
        DailyScheduler resolvingScheduler = new DailyScheduler();
        resolvingScheduler.config = config;
        resolvingScheduler.store = store;
        resolvingScheduler.clock = clock;
        resolvingScheduler.mirrorManager = new GitMirrorManager(
                home,
                "master",
                new GitMirrorManager.Remote(origin.toString(), GitCommand.Protocol.FILE),
                new GitMirrorManager.Remote(upstream.toString(), GitCommand.Protocol.FILE),
                Optional::empty,
                new DefaultProcessRunner(clock),
                new MirrorLock(),
                clock) {
            @Override
            public Optional<String> resolve(String ref) {
                return Optional.empty();
            }
        };

        resolvingScheduler.scanNow();
        assertThat(store.syncState(SyncKeys.SCAN_FAILED_SINCE)).isPresent();

        // Successful scan clears it
        scheduler.scanNow();
        assertThat(store.syncState(SyncKeys.SCAN_FAILED_SINCE)).isEmpty();
    }

    @Test
    void testJanitorRunsAfterCompletedScanInProductionOnly() throws IOException {
        int[] passes = {0};
        scheduler.janitor = new jchaos.pr.Janitor(store, null, config, clock, null) {
            @Override
            public synchronized void runJanitorPass() {
                passes[0]++;
            }
        };

        // Stage mode: the scan completes and the janitor does not run
        scheduler.config = TestConfig.of(home, Map.of("jchaos.scan.since", "2026-11-15", "jchaos.mode", "stage"));
        scheduler.scanNow();
        assertThat(passes[0]).isZero();

        // Production mode: the scan (already up to date) completes and the janitor runs
        scheduler.config = TestConfig.of(home, Map.of("jchaos.scan.since", "2026-11-15", "jchaos.mode", "production"));
        scheduler.scanNow();
        assertThat(passes[0]).isEqualTo(1);

        // A failed scan does not run the janitor
        Path upstreamBak = tmp.resolve("upstream-bak");
        Files.move(upstream, upstreamBak);
        try {
            scheduler.scanNow();
        } finally {
            Files.move(upstreamBak, upstream);
        }
        assertThat(passes[0]).isEqualTo(1);
    }
}
