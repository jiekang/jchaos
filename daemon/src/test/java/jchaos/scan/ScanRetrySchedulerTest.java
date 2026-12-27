package jchaos.scan;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import jchaos.config.JchaosConfig;
import jchaos.fakes.GitFixture;
import jchaos.fakes.MutableClock;
import jchaos.fakes.TestConfig;
import jchaos.git.DefaultProcessRunner;
import jchaos.git.GitCommand;
import jchaos.git.GitMirrorManager;
import jchaos.git.MirrorLock;
import jchaos.store.Durability;
import jchaos.store.SqliteStateStore;
import jchaos.store.SyncKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ScanRetrySchedulerTest {

    @TempDir
    Path tmp;

    Path home;
    Path upstream;
    Path origin;
    GitMirrorManager mirrorManager;
    SqliteStateStore store;
    MutableClock clock;
    DailyScheduler dailyScheduler;
    ScanRetryScheduler retryScheduler;
    JchaosConfig config;

    @BeforeEach
    void setUp() throws IOException {
        GitFixture.assumeGit();

        home = tmp.resolve("home");
        Files.createDirectories(home);

        Path upstreamSrc = tmp.resolve("upstream-src");
        Files.createDirectories(upstreamSrc);
        GitFixture.git(upstreamSrc, "init", "--quiet", "--initial-branch=master");
        GitFixture.write(upstreamSrc, "src/Main.java", "class Main {}\n");
        GitFixture.git(upstreamSrc, "add", "-A");

        Instant baseTime = Instant.parse("2026-11-01T12:00:00Z");
        Map<String, String> env = Map.of(
                "GIT_AUTHOR_DATE", baseTime.toString(),
                "GIT_COMMITTER_DATE", baseTime.toString(),
                "GIT_AUTHOR_NAME", "jchaos",
                "GIT_AUTHOR_EMAIL", "jchaos@users.noreply.github.com",
                "GIT_COMMITTER_NAME", "jchaos",
                "GIT_COMMITTER_EMAIL", "jchaos@users.noreply.github.com"
        );
        GitFixture.run(upstreamSrc, env, "commit", "--allow-empty", "--quiet", "-m", "initial");

        upstream = tmp.resolve("upstream.git");
        GitFixture.git(tmp, "clone", "--quiet", "--bare", upstreamSrc.toString(), upstream.toString());

        Path originSrc = tmp.resolve("origin-src");
        Files.createDirectories(originSrc);
        GitFixture.git(originSrc, "init", "--quiet", "--initial-branch=master");
        GitFixture.write(originSrc, "src/Main.java", "class Main {}\n");
        GitFixture.git(originSrc, "add", "-A");
        GitFixture.run(originSrc, env, "commit", "--allow-empty", "--quiet", "-m", "initial-origin");
        origin = tmp.resolve("origin.git");
        GitFixture.git(tmp, "clone", "--quiet", "--bare", originSrc.toString(), origin.toString());

        clock = new MutableClock(Instant.parse("2026-12-01T12:00:00Z"));
        store = SqliteStateStore.open(home.resolve("state.db"), clock);

        config = TestConfig.of(home, Map.of("jchaos.scan.since", "2026-11-15"));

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

        dailyScheduler = new DailyScheduler();
        dailyScheduler.config = config;
        dailyScheduler.store = store;
        dailyScheduler.mirrorManager = mirrorManager;
        dailyScheduler.clock = clock;

        retryScheduler = new ScanRetryScheduler(dailyScheduler, store);
    }

    private ScanRetryScheduler trackingRetry(AtomicBoolean scanned) {
        DailyScheduler trackingScheduler = new DailyScheduler() {
            @Override
            public synchronized void scanNow() {
                scanned.set(true);
            }
        };
        trackingScheduler.store = store;
        trackingScheduler.clock = clock;
        return new ScanRetryScheduler(trackingScheduler, store);
    }

    @Test
    void retryDoesNothingWhenNoFailureMarkerAndLastScanIsRecent() {
        AtomicBoolean scanned = new AtomicBoolean(false);
        store.run(Durability.NORMAL, writer ->
                writer.putSyncState("last_scan_at", clock.instant().minusSeconds(3600).toString()));
        assertThat(store.syncState(SyncKeys.SCAN_FAILED_SINCE)).isEmpty();

        trackingRetry(scanned).retryIfNeeded();

        assertThat(scanned).isFalse();
    }

    @Test
    void retryCatchesUpWhenLastScanIsOlderThan24Hours() {
        AtomicBoolean scanned = new AtomicBoolean(false);
        store.run(Durability.NORMAL, writer ->
                writer.putSyncState("last_scan_at", clock.instant().minusSeconds(25 * 3600).toString()));
        assertThat(store.syncState(SyncKeys.SCAN_FAILED_SINCE)).isEmpty();

        trackingRetry(scanned).retryIfNeeded();

        assertThat(scanned).isTrue();
    }

    @Test
    void retryCallsScanNowAndClearsMarkerOnSuccess() {
        store.run(Durability.NORMAL, writer -> {
            writer.putSyncState(SyncKeys.SCAN_FAILED_SINCE, "2026-12-01T11:00:00Z");
        });
        assertThat(store.syncState(SyncKeys.SCAN_FAILED_SINCE)).isPresent();

        retryScheduler.retryIfNeeded();

        assertThat(store.syncState(SyncKeys.SCAN_FAILED_SINCE)).isEmpty();
        assertThat(store.syncState(SyncKeys.LAST_SCAN_OK)).isPresent();
    }

    @Test
    void retryLeavesMarkerWhenScanStillFails() throws IOException {
        String failedSince = "2026-12-01T11:00:00Z";
        store.run(Durability.NORMAL, writer -> {
            writer.putSyncState(SyncKeys.SCAN_FAILED_SINCE, failedSince);
        });

        Path upstreamBak = tmp.resolve("upstream-bak");
        Files.move(upstream, upstreamBak);

        try {
            retryScheduler.retryIfNeeded();
            assertThat(store.syncState(SyncKeys.SCAN_FAILED_SINCE)).contains(failedSince);
        } finally {
            Files.move(upstreamBak, upstream);
        }
    }
}
