package jchaos.supervisor;

import static jchaos.fakes.GitFixture.git;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import jchaos.git.IntakeRepository;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.recovery.RecoveryWorld;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.JobPatch;
import jchaos.store.NewJob;
import jchaos.supervisor.FakePodman.Exit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WP6.1: the supervisor's part of the recovery pass (architecture 3.4.3 steps 1, 3, 4 and 5): harvest, reattach,
 * lost, requeue, the intake refs, and the orphan sweep. Real SQLite, a real mirror, a scripted {@link FakePodman}.
 */
class SupervisorRecoveryTest {

    private static final String BUG = "JDK-8212345";
    private static final String BRANCH = "backport/JDK-8212345";

    @TempDir
    Path tmp;

    RecoveryWorld world;
    String upstreamSha;

    @BeforeEach
    void setUp() {
        world = new RecoveryWorld(tmp, Map.of());
        upstreamSha = world.baseSha;
        git(world.origin, "branch", BRANCH, "master");
    }

    @AfterEach
    void tearDown() {
        world.close();
    }

    // ---- helpers

    private String launchAuthor() {
        return world.launchAuthor(BUG, BRANCH);
    }

    private FakePodman.Script commits() {
        return RecoveryWorld.authorCommits(BUG);
    }

    private Job job(String id) {
        return world.store.job(id).orElseThrow();
    }

    private Path jobDir(String id) {
        return world.home.resolve("jobs").resolve(id);
    }

    private List<String> eventTypes(String id) {
        return world.store.eventsOf(job(id).bugId(), 200).stream()
                .filter(e -> e.jobId().filter(id::equals).isPresent())
                .map(Event::type)
                .toList()
                .reversed();
    }

    private String crashedWith(FakePodman.Script script) {
        world.podman.script = script;
        String id = launchAuthor();
        world.restart(); // the daemon was killed: a new supervisor over the same store, containers and files
        return id;
    }

    // ---- step 4: reattach

    @Test
    void aRunningContainerIsReattachedAndItsLeaseRenewed() {
        String id = crashedWith((spec, workspace, jobDir) -> Exit.RUNNING);
        world.clock.advance(Duration.ofSeconds(20));

        ContainerSupervisor.Recovered recovered = world.supervisor.recover(false);

        assertThat(recovered).isEqualTo(new ContainerSupervisor.Recovered(0, 1, 0, 0));
        assertThat(job(id).state()).isEqualTo(JobState.RUNNING);
        assertThat(job(id).leaseUntil()).isPresent();
        assertThat(job(id).leaseUntil().orElseThrow()).isAfter(world.clock.instant());
        assertThat(world.podman.kills).isEmpty();
    }

    // ---- step 3: harvest

    @Test
    void aContainerThatExitedWhileTheDaemonWasDownIsHarvestedAsNormal() {
        String id = crashedWith(commits());

        ContainerSupervisor.Recovered recovered = world.supervisor.recover(false);

        assertThat(recovered.harvested()).isEqualTo(1);
        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(world.mirror.resolve(IntakeRepository.mirrorRef(id))).isPresent();
        assertThat(eventTypes(id)).containsSubsequence(EventTypes.JOB_STARTED, EventTypes.JOB_SUCCEEDED);
    }

    @Test
    void aValidResultWithoutAContainerIsProcessedAsANormalCompletion() {
        String id = crashedWith(commits());
        world.podman.forget(ContainerSupervisor.containerName(id));

        ContainerSupervisor.Recovered recovered = world.supervisor.recover(false);

        assertThat(recovered.harvested()).isEqualTo(1);
        Job job = job(id);
        assertThat(job.state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(job.exitCode()).hasValue(0);
        assertThat(job.resultJson()).get().asString().contains("READY");
        assertThat(world.mirror.resolve(IntakeRepository.mirrorRef(id))).isPresent();
    }

    // ---- lease rules

    @Test
    void aRunningJobWithoutAContainerOrResultIsLostOnlyWhenItsLeaseExpired() {
        String id = world.nextJobId();
        world.store.run(Durability.NORMAL, w -> {
            w.insertJob(new NewJob(id, BUG, JobKind.AUTHOR, "fp-" + id));
            w.transitionJob(id, JobState.QUEUED, JobPatch.to(JobState.RUNNING)
                    .setStartedAt(world.clock.instant())
                    .setLeaseUntil(world.clock.instant().plusSeconds(30)));
        });

        ContainerSupervisor.Recovered early = world.supervisor.recover(false);
        assertThat(early).isEqualTo(new ContainerSupervisor.Recovered(0, 1, 0, 0));
        assertThat(job(id).state()).isEqualTo(JobState.RUNNING);

        world.clock.advance(Duration.ofSeconds(31));
        ContainerSupervisor.Recovered late = world.supervisor.recover(false);

        assertThat(late).isEqualTo(new ContainerSupervisor.Recovered(0, 0, 1, 1));
        assertThat(job(id).state()).isEqualTo(JobState.QUEUED);
        assertThat(job(id).attempt()).isEqualTo(1);
        assertThat(eventTypes(id)).contains(EventTypes.JOB_LOST, EventTypes.JOB_QUEUED);
    }

    @Test
    void aRebootMakesEveryRunningJobLostAtOnceWithoutConsumingAnAttempt() {
        String id = crashedWith((spec, workspace, jobDir) -> Exit.RUNNING);

        ContainerSupervisor.Recovered recovered = world.supervisor.recover(true);

        assertThat(recovered).isEqualTo(new ContainerSupervisor.Recovered(0, 0, 1, 1));
        Job job = job(id);
        assertThat(job.state()).isEqualTo(JobState.QUEUED);
        assertThat(job.attempt()).isEqualTo(1);
        assertThat(world.store.eventsOf(BUG, 50).stream().filter(e -> e.type().equals(EventTypes.JOB_LOST)).findFirst()
                        .orElseThrow().detailJson())
                .get().asString().contains("REBOOT");
        assertThat(world.home.resolve("worktrees").resolve(id)).doesNotExist();
        assertThat(jobDir(id)).doesNotExist();
    }

    @Test
    void anInterruptedJobIsRequeuedWithTheSameAttempt() {
        String id = world.job(BUG, JobKind.AUTHOR, JobState.RUNNING, null);
        world.store.run(Durability.NORMAL, w -> w.transitionJob(
                id, JobState.RUNNING, JobPatch.to(JobState.INTERRUPTED)));

        ContainerSupervisor.Recovered recovered = world.supervisor.recover(false);

        assertThat(recovered.requeued()).isEqualTo(1);
        assertThat(job(id).state()).isEqualTo(JobState.QUEUED);
        assertThat(job(id).attempt()).isEqualTo(1);
    }

    // ---- step 1: intake refs

    private String succeededAuthor() {
        world.podman.script = commits();
        String id = launchAuthor();
        world.supervisor.tick();
        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        return id;
    }

    private void loseTheMirrorRef(String id) {
        git(world.home.resolve("mirror.git"), "update-ref", "-d", IntakeRepository.mirrorRef(id));
        assertThat(world.mirror.resolve(IntakeRepository.mirrorRef(id))).isEmpty();
    }

    @Test
    void anIntakeRefLostWithTheMirrorIsFetchedAgainFromTheBundle() {
        String id = succeededAuthor();
        String head = world.mirror.resolve(IntakeRepository.mirrorRef(id)).orElseThrow();
        loseTheMirrorRef(id);

        assertThat(world.supervisor.restoreIntakeRef(job(id))).isEqualTo(ContainerSupervisor.Restored.RESTORED);

        assertThat(world.mirror.resolve(IntakeRepository.mirrorRef(id))).contains(head);
        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
    }

    @Test
    void aPresentIntakeRefIsLeftAlone() {
        String id = succeededAuthor();

        assertThat(world.supervisor.restoreIntakeRef(job(id))).isEqualTo(ContainerSupervisor.Restored.PRESENT);
    }

    @Test
    void aMissingBundleRequeuesTheJobWithoutConsumingAnAttempt() throws IOException {
        String id = succeededAuthor();
        loseTheMirrorRef(id);
        Files.delete(jobDir(id).resolve("result.bundle"));

        assertThat(world.supervisor.restoreIntakeRef(job(id))).isEqualTo(ContainerSupervisor.Restored.REQUEUED);

        Job job = job(id);
        assertThat(job.state()).isEqualTo(JobState.QUEUED);
        assertThat(job.attempt()).isEqualTo(1);
        assertThat(job.resultJson()).isEmpty();
        assertThat(job.finishedAt()).isEmpty();
        assertThat(eventTypes(id)).endsWith(EventTypes.JOB_QUEUED);
    }

    @Test
    void aCorruptBundleRequeuesTheJobWithoutConsumingAnAttempt() throws IOException {
        String id = succeededAuthor();
        loseTheMirrorRef(id);
        Files.writeString(jobDir(id).resolve("result.bundle"), "this is not a bundle");

        assertThat(world.supervisor.restoreIntakeRef(job(id))).isEqualTo(ContainerSupervisor.Restored.REQUEUED);

        assertThat(job(id).state()).isEqualTo(JobState.QUEUED);
        assertThat(job(id).attempt()).isEqualTo(1);
    }

    @Test
    void restoreIntakeRefsLooksOnlyAtResultsThatAreNotProcessedYet() {
        world.candidate(BUG, "A fix", upstreamSha, CandidateStatus.AUTHORING, null);
        String id = succeededAuthor();
        loseTheMirrorRef(id);

        assertThat(world.supervisor.restoreIntakeRefs()).isEqualTo(1);
        assertThat(world.mirror.resolve(IntakeRepository.mirrorRef(id))).isPresent();

        // once the candidate has moved on (the branch was pushed), a missing ref is of no interest
        world.store.run(Durability.NORMAL, w -> w.updateCandidate(
                BUG, java.util.Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.PR_OPEN)));
        loseTheMirrorRef(id);
        assertThat(world.supervisor.restoreIntakeRefs()).isZero();
        assertThat(world.mirror.resolve(IntakeRepository.mirrorRef(id))).isEmpty();
    }

    // ---- step 5: orphans

    @Test
    void refsContainersAndWorktreesOfNoNeededJobAreSwept() {
        String kept = succeededAuthor();
        String orphanRef = world.nextJobId();
        git(world.home.resolve("mirror.git"), "update-ref", IntakeRepository.mirrorRef(orphanRef), world.baseSha);
        String failed = world.job(BUG, JobKind.AUTHOR, JobState.FAILED, null);
        git(world.home.resolve("mirror.git"), "update-ref", IntakeRepository.mirrorRef(failed), world.baseSha);
        world.podman.script = (spec, workspace, jobDir) -> Exit.RUNNING;
        String running = launchAuthor(); // its container outlives the job: the job ended, the container was not removed
        world.store.run(Durability.NORMAL, w -> w.transitionJob(
                running, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("{}")));

        int removed = world.supervisor.sweepOrphans();

        assertThat(world.mirror.resolve(IntakeRepository.mirrorRef(orphanRef))).isEmpty();
        assertThat(world.mirror.resolve(IntakeRepository.mirrorRef(failed))).isEmpty();
        assertThat(world.mirror.resolve(IntakeRepository.mirrorRef(kept))).isPresent();
        assertThat(world.podman.exists(ContainerSupervisor.containerName(running))).isFalse();
        assertThat(world.home.resolve("worktrees").resolve(running)).doesNotExist();
        assertThat(removed).isEqualTo(4); // the container, the worktree and the two refs
    }
}
