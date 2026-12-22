package jchaos.ops;

import static jchaos.fakes.GitFixture.git;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import jchaos.git.IntakeRepository;
import jchaos.git.WorktreeBase;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.recovery.RecoveryWorld;
import jchaos.scan.DailyScheduler;
import jchaos.store.CandidatePatch;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.JobPatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WP6.3: the disk guard collection (architecture 9, 14.4) on real SQLite, a real mirror and real files, and
 * {@code jchaosctl gc} through the command consumer.
 */
class DiskGuardTest {

    private static final String BUG = "JDK-8212345";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long MIB = 1L << 20;

    @TempDir
    Path tmp;

    RecoveryWorld world;
    DiskGuard guard;

    @BeforeEach
    void setUp() {
        world = new RecoveryWorld(tmp, Map.of());
        guard = new DiskGuard(world.store, world.mirror, world.intake, world.config);
    }

    @AfterEach
    void tearDown() {
        world.close();
    }

    // ---- helpers

    /** A job in {@code state}, finished one minute after the previous call, with a directory and (for agents) an intake ref. */
    private String finishedJob(JobKind kind, JobState state) throws IOException {
        world.clock.advance(Duration.ofMinutes(1));
        String id = world.job(BUG, kind, state, null);
        Path dir = Files.createDirectories(jobDir(id));
        Files.writeString(dir.resolve("job.log"), "log");
        if (kind == JobKind.AUTHOR || kind == JobKind.FIX) {
            git(world.home.resolve("mirror.git"), "update-ref", IntakeRepository.mirrorRef(id), world.baseSha);
        }
        return id;
    }

    private Path jobDir(String id) {
        return world.home.resolve("jobs").resolve(id);
    }

    private Path worktree(String id) {
        return world.home.resolve("worktrees").resolve(id);
    }

    private boolean hasRef(String id) {
        return world.mirror.resolve(IntakeRepository.mirrorRef(id)).isPresent();
    }

    private void giveWorktree(String id) {
        world.mirror.createWorktree(id, new WorktreeBase.BaseTip());
        Job job = world.store.job(id).orElseThrow();
        world.store.run(Durability.NORMAL, w -> w.transitionJob(
                id, job.state(), JobPatch.to(job.state()).setWorktreePath(worktree(id).toString())));
    }

    private Job job(String id) {
        return world.store.job(id).orElseThrow();
    }

    private JsonNode lastGuardEvent() {
        List<Event> events = world.store.eventsByType(EventTypes.DISK_GUARD, 0, 100);
        assertThat(events).isNotEmpty();
        try {
            return JSON.readTree(events.get(events.size() - 1).detailJson().orElseThrow());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void sparseFile(Path file, long size, Instant modified) throws IOException {
        Files.createDirectories(file.getParent());
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
            raf.setLength(size);
        }
        Files.setLastModifiedTime(file, FileTime.from(modified));
    }

    // ---- finished worktrees

    @Test
    void theWorktreesOfFinishedJobsAreRemovedAndAFailedJobsPathIsCleared() throws IOException {
        String succeeded = finishedJob(JobKind.REVIEW, JobState.SUCCEEDED);
        String failed = finishedJob(JobKind.AUTHOR, JobState.FAILED);
        giveWorktree(succeeded);
        giveWorktree(failed);
        assertThat(worktree(succeeded)).exists();
        assertThat(job(failed).worktreePath()).isPresent();

        DiskGuard.Collected collected = guard.collect("test");

        assertThat(collected.worktrees()).isEqualTo(2);
        assertThat(worktree(succeeded)).doesNotExist();
        assertThat(worktree(failed)).doesNotExist();
        assertThat(world.mirror.listWorktrees()).isEmpty();
        assertThat(job(failed).worktreePath()).isEmpty();
        assertThat(job(failed).state()).isEqualTo(JobState.FAILED);
    }

    @Test
    void theWorktreeOfARunningJobIsNeverTouched() throws IOException {
        String running = world.job(BUG, JobKind.REVIEW, JobState.RUNNING, null);
        world.mirror.createWorktree(running, new WorktreeBase.BaseTip());

        guard.collect("test");

        assertThat(worktree(running)).exists();
        assertThat(job(running).state()).isEqualTo(JobState.RUNNING);
    }

    // ---- job directories

    @Test
    void theJobDirectoriesOfSucceededAndFailedJobsAreRemovedWithTheirIntakeRefs() throws IOException {
        String succeeded = finishedJob(JobKind.AUTHOR, JobState.SUCCEEDED);
        String failed = finishedJob(JobKind.FIX, JobState.FAILED);
        String review = finishedJob(JobKind.REVIEW, JobState.SUCCEEDED);
        assertThat(hasRef(succeeded)).isTrue();

        DiskGuard.Collected collected = guard.collect("test");

        assertThat(collected.jobDirectories()).isEqualTo(3);
        assertThat(jobDir(succeeded)).doesNotExist();
        assertThat(jobDir(failed)).doesNotExist();
        assertThat(jobDir(review)).doesNotExist();
        assertThat(hasRef(succeeded)).isFalse();
        assertThat(hasRef(failed)).isFalse();
    }

    @Test
    void theJobDirectoriesOfJobsInOtherStatesStay() throws IOException {
        String running = finishedJob(JobKind.REVIEW, JobState.RUNNING);
        String queued = finishedJob(JobKind.REVIEW, JobState.QUEUED);
        String cancelled = finishedJob(JobKind.REVIEW, JobState.CANCELLED);

        guard.collect("test");

        assertThat(jobDir(running)).exists();
        assertThat(jobDir(queued)).exists();
        assertThat(jobDir(cancelled)).exists();
    }

    @Test
    void theRemovalOrderIsSucceededOldestFirstThenFailedOldestFirst() throws IOException {
        String failedOldest = finishedJob(JobKind.REVIEW, JobState.FAILED);
        String succeededOld = finishedJob(JobKind.REVIEW, JobState.SUCCEEDED);
        String failedNew = finishedJob(JobKind.REVIEW, JobState.FAILED);
        String succeededNew = finishedJob(JobKind.REVIEW, JobState.SUCCEEDED);

        List<Job> all = List.of(failedNew, succeededNew, failedOldest, succeededOld).stream().map(this::job).toList();

        assertThat(DiskGuard.removalOrder(all).stream().map(Job::jobId))
                .containsExactly(succeededOld, succeededNew, failedOldest, failedNew);
    }

    @Test
    void aSucceededAuthorJobWhoseResultIsNotProcessedYetKeepsItsDirectoryAndIntakeRef() throws IOException {
        world.candidate(BUG, "title", world.baseSha, CandidateStatus.AUTHORING, null);
        String waiting = finishedJob(JobKind.AUTHOR, JobState.SUCCEEDED);

        DiskGuard.Collected before = guard.collect("test");

        assertThat(before.jobDirectories()).isZero();
        assertThat(jobDir(waiting)).exists();
        assertThat(hasRef(waiting)).isTrue();

        world.store.run(Durability.NORMAL, w -> w.updateCandidate(
                BUG, java.util.Optional.empty(), CandidatePatch.create().setStatus(CandidateStatus.REVIEWING)));

        DiskGuard.Collected after = guard.collect("test");

        assertThat(after.jobDirectories()).isEqualTo(1);
        assertThat(jobDir(waiting)).doesNotExist();
        assertThat(hasRef(waiting)).isFalse();
    }

    @Test
    void aSecondCollectionFindsNothingLeftToRemove() throws IOException {
        finishedJob(JobKind.AUTHOR, JobState.SUCCEEDED);
        finishedJob(JobKind.REVIEW, JobState.FAILED);
        guard.collect("test");

        DiskGuard.Collected again = guard.collect("test");

        assertThat(again.worktrees()).isZero();
        assertThat(again.jobDirectories()).isZero();
        assertThat(again.ccacheBytes()).isZero();
    }

    // ---- ccache

    @Test
    void theCcacheIsPrunedOldestFirstDownToTheCapAndNoFurther() throws IOException {
        Path ccache = world.home.resolve("ccache");
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        sparseFile(ccache.resolve("a/old"), 10 * MIB, base);
        sparseFile(ccache.resolve("b/middle"), 10 * MIB, base.plusSeconds(10));
        sparseFile(ccache.resolve("c/new"), 10 * MIB, base.plusSeconds(20));

        long removed = DiskGuard.pruneCcache(ccache, 15 * MIB);

        assertThat(removed).isEqualTo(20 * MIB);
        assertThat(ccache.resolve("a/old")).doesNotExist();
        assertThat(ccache.resolve("b/middle")).doesNotExist();
        assertThat(ccache.resolve("c/new")).exists();
    }

    @Test
    void aCcacheWithinTheCapIsLeftAloneAndAMissingOneIsFine() throws IOException {
        Path ccache = world.home.resolve("ccache");
        assertThat(DiskGuard.pruneCcache(ccache, MIB)).isZero();
        sparseFile(ccache.resolve("only"), 10 * MIB, Instant.parse("2026-01-01T00:00:00Z"));

        assertThat(DiskGuard.pruneCcache(ccache, 10 * MIB)).isZero();

        assertThat(ccache.resolve("only")).exists();
    }

    @Test
    void theCollectionPrunesTheCcacheToTheConfiguredGigabytes() throws IOException {
        Path ccache = world.home.resolve("ccache");
        long limit = (long) world.config.limits().ccacheGb() << 30;
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        sparseFile(ccache.resolve("old"), limit, base);
        sparseFile(ccache.resolve("new"), limit, base.plusSeconds(60));

        DiskGuard.Collected collected = guard.collect("test");

        assertThat(collected.ccacheBytes()).isEqualTo(limit);
        assertThat(ccache.resolve("old")).doesNotExist();
        assertThat(ccache.resolve("new")).exists();
    }

    // ---- mirror gc

    @Test
    void theMirrorIsGarbageCollectedWhenNoJobIsRunning() {
        DiskGuard.Collected collected = guard.collect("test");

        assertThat(collected.mirrorGc()).isTrue();
        assertThat(lastGuardEvent().get("mirror_gc").asBoolean()).isTrue();
    }

    @Test
    void theMirrorIsLeftAloneWhileAJobIsRunning() {
        world.job(BUG, JobKind.REVIEW, JobState.RUNNING, null);

        DiskGuard.Collected collected = guard.collect("test");

        assertThat(collected.mirrorGc()).isFalse();
        assertThat(lastGuardEvent().get("mirror_gc").asBoolean()).isFalse();
    }

    // ---- the event and the compatible constructor

    @Test
    void theCollectionRecordsOneDiskGuardEventWithTheSourceAndTheCounts() throws IOException {
        finishedJob(JobKind.AUTHOR, JobState.FAILED);

        guard.collect("low_space");

        assertThat(world.store.eventsByType(EventTypes.DISK_GUARD, 0, 100)).hasSize(1);
        JsonNode detail = lastGuardEvent();
        assertThat(detail.get("source").asText()).isEqualTo("low_space");
        assertThat(detail.get("job_directories").asInt()).isEqualTo(1);
        assertThat(detail.get("worktrees").asInt()).isZero();
        assertThat(detail.has("free_gb")).isTrue();
    }

    @Test
    void theTwoArgumentGuardOnlyRecordsTheFreeSpace() throws IOException {
        String id = finishedJob(JobKind.AUTHOR, JobState.SUCCEEDED);
        DiskGuard legacy = new DiskGuard(world.store, world.mirror);

        legacy.collect();

        assertThat(jobDir(id)).exists();
        assertThat(lastGuardEvent().get("source").asText()).isEqualTo("command");
        assertThat(lastGuardEvent().has("job_directories")).isFalse();
    }

    @Test
    void aJobWhoseIntakeRefCannotBeDeletedKeepsItsDirectoryAndDoesNotStopTheOtherJobsOrTheLaterSteps() throws IOException {
        String stuck = finishedJob(JobKind.AUTHOR, JobState.SUCCEEDED);
        String other = finishedJob(JobKind.AUTHOR, JobState.SUCCEEDED);
        // a leftover lock makes `git update-ref -d` fail for the first job
        Files.createFile(world.home.resolve("mirror.git/" + IntakeRepository.mirrorRef(stuck) + ".lock"));
        Path ccache = world.home.resolve("ccache");
        long limit = (long) world.config.limits().ccacheGb() << 30;
        sparseFile(ccache.resolve("old"), limit, Instant.parse("2026-01-01T00:00:00Z"));
        sparseFile(ccache.resolve("new"), limit, Instant.parse("2026-01-02T00:00:00Z"));

        DiskGuard.Collected collected = guard.collect("test");

        assertThat(collected.jobDirectories()).isEqualTo(1);
        assertThat(jobDir(stuck)).exists();
        assertThat(hasRef(stuck)).isTrue();
        assertThat(jobDir(other)).doesNotExist();
        assertThat(hasRef(other)).isFalse();
        assertThat(collected.ccacheBytes()).isEqualTo(limit);
        assertThat(collected.mirrorGc()).isTrue();
    }

    // ---- jchaosctl gc

    @Test
    void jchaosctlGcRunsTheCollectionThroughTheCommandConsumerAndRecordsTheCommand() throws IOException {
        String id = finishedJob(JobKind.AUTHOR, JobState.FAILED);
        giveWorktree(id);
        CommandConsumer consumer = new CommandConsumer(
                world.store, world.config, world.clock, world.podman, new DailyScheduler(), guard, null);
        String commandId = CommandFiles.write(world.home, world.clock, OperatorCommand.Name.GC, Map.of());

        consumer.processPending();

        assertThat(world.store.commandApplied(commandId)).isTrue();
        assertThat(jobDir(id)).doesNotExist();
        assertThat(worktree(id)).doesNotExist();
        assertThat(hasRef(id)).isFalse();
        assertThat(lastGuardEvent().get("source").asText()).isEqualTo("command");
        assertThat(CommandFiles.commandsDirectory(world.home).toFile().list()).isEmpty();
    }
}
