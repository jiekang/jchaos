package jchaos.recovery;

import static jchaos.fakes.GitFixture.git;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import jchaos.git.IntakeRepository;
import jchaos.github.Labels;
import jchaos.github.Markers;
import jchaos.github.OpContext;
import jchaos.model.CandidateStatus;
import jchaos.model.JobState;
import jchaos.pr.Janitor;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.SyncKeys;
import jchaos.supervisor.FakePodman.Exit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** WP6.1: {@link RecoveryPass} over a real store, mirror and supervisor and a fake GitHub. */
class RecoveryPassTest {

    private static final String BUG = "JDK-8212345";
    private static final String BRANCH = "backport/JDK-8212345";

    @TempDir
    Path tmp;

    RecoveryWorld world;
    final AtomicInteger bootstraps = new AtomicInteger();
    final AtomicInteger janitorRuns = new AtomicInteger();

    @AfterEach
    void tearDown() {
        world.close();
    }

    private RecoveryWorld world(Map<String, String> overrides) {
        world = new RecoveryWorld(tmp, overrides);
        git(world.origin, "branch", BRANCH, "master");
        return world;
    }

    private RecoveryReport run(boolean rebooted) {
        Janitor counting = new Janitor(world.store, world.gateway, world.config, world.clock, world.resultProcessor) {
            @Override
            public void runJanitorPass() {
                janitorRuns.incrementAndGet();
            }
        };
        RecoveryPass pass = new RecoveryPass(world.store, world.mirror, world.supervisor, world.gateway, counting, world.reconciler, world.config);
        return pass.run(rebooted, bootstraps::incrementAndGet);
    }

    private Event recoveryEvent() {
        List<Event> events = world.store.eventsByType(EventTypes.RECOVERY_PASS, 0, 10);
        assertThat(events).hasSize(1);
        return events.getFirst();
    }

    @Test
    void aCleanStartChangesNothingAndRecordsTheEvent() {
        world(Map.of());

        RecoveryReport report = run(false);

        assertThat(report.steps()).containsExactly(
                Map.entry(RecoveryReport.REPAIR_GIT, RecoveryReport.OK),
                Map.entry(RecoveryReport.CHECK_SQLITE, RecoveryReport.OK),
                Map.entry(RecoveryReport.HARVEST_RESULTS, RecoveryReport.OK),
                Map.entry(RecoveryReport.REATTACH_OR_REQUEUE, RecoveryReport.OK),
                Map.entry(RecoveryReport.RESET_WORKSPACES, RecoveryReport.OK),
                Map.entry(RecoveryReport.RECONCILE_GITHUB, RecoveryReport.OK),
                Map.entry(RecoveryReport.RELEASE_DISPATCHER, RecoveryReport.OK));
        assertThat(report.complete()).isTrue();
        assertThat(recoveryEvent().detailJson()).get().asString()
                .contains("\"steps\"")
                .contains("repair_git")
                .contains("\"rebooted\":false")
                .contains("\"reconcile_actions\":0")
                .contains("\"reconcile_failures\":0");
        assertThat(bootstraps).hasValue(1);
        assertThat(janitorRuns).hasValue(1);
    }

    @Test
    void theReconciliationActionsAreCountedInTheRecoveryEvent() {
        world(Map.of());
        world.candidate(BUG, "A fix", world.baseSha, CandidateStatus.QUEUED, null);

        RecoveryReport report = run(false);

        assertThat(report.steps()).containsEntry(RecoveryReport.RECONCILE_GITHUB, RecoveryReport.REPAIRED);
        assertThat(recoveryEvent().detailJson()).get().asString()
                .contains("\"reconcile_actions\":1")
                .contains("\"reconcile_failures\":0");
        assertThat(world.gateway.issues()).hasSize(1);
    }

    @Test
    void theJanitorRunsInProductionModeOnly() {
        world(Map.of("jchaos.mode", "stage"));

        run(false);

        assertThat(bootstraps).hasValue(1);
        assertThat(janitorRuns).hasValue(0);
    }

    @Test
    void aStaleMirrorLockIsRemoved() throws IOException {
        world(Map.of());
        Files.writeString(world.home.resolve("mirror.git").resolve("refs/heads/stale.lock"), "");

        RecoveryReport report = run(false);

        assertThat(report.steps()).containsEntry(RecoveryReport.REPAIR_GIT, RecoveryReport.REPAIRED);
        assertThat(world.home.resolve("mirror.git").resolve("refs/heads/stale.lock")).doesNotExist();
    }

    @Test
    void anUnusableDatabaseIsRebuiltFromGitHub() throws IOException {
        world(Map.of());
        String commit = "0123456789abcdef0123456789abcdef01234567";
        world.gateway.ensureIssue(
                OpContext.bug(BUG),
                new Markers.BackportMarker(BUG, commit),
                "[backport] " + BUG + ": A fix",
                "body",
                java.util.Set.of(Labels.BACKPORT, CandidateStatus.QUEUED.label()));
        world.store.close();
        Files.writeString(world.home.resolve("state.db"), "this is not a database at all, sorry");
        assertThat(DatabaseRecovery.moveAsideIfUnusable(world.home, world.clock)).isTrue();
        world.restart();

        RecoveryReport report = run(false);

        assertThat(report.steps()).containsEntry(RecoveryReport.CHECK_SQLITE, RecoveryReport.REPAIRED);
        assertThat(world.store.candidate(BUG)).isPresent();
        assertThat(world.store.candidate(BUG).orElseThrow().status()).isEqualTo(CandidateStatus.QUEUED);
        assertThat(world.store.eventsByType(EventTypes.DB_REBUILT, 0, 10)).hasSize(1);
        assertThat(recoveryEvent().detailJson()).get().asString().contains("candidates_rebuilt");
    }

    @Test
    void aRebootMakesTheRunningJobsLostAndRequeuesThemWithoutConsumingAnAttempt() {
        world(Map.of());
        world.podman.script = (spec, workspace, jobDir) -> Exit.RUNNING;
        String id = world.launchAuthor(BUG, BRANCH);
        world.restart();

        RecoveryReport report = run(true);

        assertThat(report.steps()).containsEntry(RecoveryReport.REATTACH_OR_REQUEUE, RecoveryReport.REPAIRED);
        assertThat(world.store.job(id).orElseThrow().state()).isEqualTo(JobState.QUEUED);
        assertThat(world.store.job(id).orElseThrow().attempt()).isEqualTo(1);
        assertThat(recoveryEvent().detailJson()).get().asString().contains("\"rebooted\":true");
    }

    @Test
    void aFinishedContainerIsHarvested() {
        world(Map.of());
        world.podman.script = RecoveryWorld.authorCommits(BUG);
        String id = world.launchAuthor(BUG, BRANCH);
        world.restart();

        RecoveryReport report = run(false);

        assertThat(report.steps()).containsEntry(RecoveryReport.HARVEST_RESULTS, RecoveryReport.REPAIRED);
        assertThat(world.store.job(id).orElseThrow().state()).isEqualTo(JobState.SUCCEEDED);
    }

    @Test
    void anIntakeRefLostWithTheMirrorIsRestoredAndOrphanRefsAreSwept() {
        world(Map.of());
        world.candidate(BUG, "A fix", world.baseSha, CandidateStatus.AUTHORING, null);
        world.podman.script = RecoveryWorld.authorCommits(BUG);
        String id = world.launchAuthor(BUG, BRANCH);
        world.supervisor.tick();
        git(world.home.resolve("mirror.git"), "update-ref", "-d", IntakeRepository.mirrorRef(id));
        String orphan = world.nextJobId();
        git(world.home.resolve("mirror.git"), "update-ref", IntakeRepository.mirrorRef(orphan), world.baseSha);

        RecoveryReport report = run(false);

        assertThat(report.steps())
                .containsEntry(RecoveryReport.REPAIR_GIT, RecoveryReport.REPAIRED)
                .containsEntry(RecoveryReport.RESET_WORKSPACES, RecoveryReport.REPAIRED);
        assertThat(world.mirror.resolve(IntakeRepository.mirrorRef(id))).isPresent();
        assertThat(world.mirror.resolve(IntakeRepository.mirrorRef(orphan))).isEmpty();
    }

    @Test
    void theFirstWatchCycleIgnoresTheStoredWatermarkAndEtags() {
        world(Map.of());
        world.store.run(Durability.NORMAL, w -> {
            w.putSyncState(SyncKeys.ISSUES_WATERMARK, "2026-12-01T00:00:00Z");
            w.putSyncState(SyncKeys.ISSUES_ETAG, "\"abc\"");
            w.putSyncState(SyncKeys.PRS_ETAG, "\"def\"");
            w.putSyncState(SyncKeys.CONTROL_ISSUE, "7");
        });

        RecoveryReport report = run(false);

        assertThat(report.steps()).containsEntry(RecoveryReport.RELEASE_DISPATCHER, RecoveryReport.REPAIRED);
        assertThat(world.store.syncState(SyncKeys.ISSUES_WATERMARK)).isEmpty();
        assertThat(world.store.syncState(SyncKeys.ISSUES_ETAG)).isEmpty();
        assertThat(world.store.syncState(SyncKeys.PRS_ETAG)).isEmpty();
        assertThat(world.store.syncState(SyncKeys.CONTROL_ISSUE)).contains("7");
    }

    @Test
    void aStepThatThrowsIsRecordedAndTheOthersStillRun() {
        world(Map.of());
        Janitor throwing = new Janitor(world.store, world.gateway, world.config, world.clock, world.resultProcessor) {
            @Override
            public void runJanitorPass() {
                throw new IllegalStateException("boom");
            }
        };
        RecoveryPass pass = new RecoveryPass(world.store, world.mirror, world.supervisor, world.gateway, throwing, world.reconciler, world.config);

        RecoveryReport report = pass.run(false, bootstraps::incrementAndGet);

        assertThat(report.steps()).containsEntry(RecoveryReport.RELEASE_DISPATCHER, RecoveryReport.FAILED);
        assertThat(report.complete()).isFalse();
        assertThat(world.store.eventsByType(EventTypes.RECOVERY_PASS, 0, 10)).hasSize(1);
    }
}
