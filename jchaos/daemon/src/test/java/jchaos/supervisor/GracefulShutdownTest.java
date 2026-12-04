package jchaos.supervisor;

import static jchaos.fakes.GitFixture.git;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import jchaos.git.WorktreeBase;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.recovery.RecoveryWorld;
import jchaos.result.JobInput;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.NewJob;
import jchaos.supervisor.FakePodman.Exit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WP6.3: the graceful shutdown of architecture 3.3 step 4, {@link ContainerSupervisor#drain}. Real SQLite, a real
 * mirror, a scripted {@link FakePodman}.
 */
class GracefulShutdownTest {

    private static final String BUG = "JDK-8212345";
    private static final String BRANCH = "backport/JDK-8212345";

    @TempDir
    Path tmp;

    RecoveryWorld world;

    @BeforeEach
    void setUp() {
        world = new RecoveryWorld(tmp, Map.of());
        git(world.origin, "branch", BRANCH, "master");
    }

    @AfterEach
    void tearDown() {
        world.close();
    }

    private Job job(String id) {
        return world.store.job(id).orElseThrow();
    }

    private List<Event> events(String type) {
        return world.store.eventsOf(BUG, 200).stream().filter(e -> e.type().equals(type)).toList();
    }

    // ---- the grace period

    @Test
    void aRunningJobIsInterruptedWhenTheGraceIsOver() {
        world.podman.script = (spec, workspace, jobDir) -> Exit.RUNNING;
        String id = world.launchAuthor(BUG, BRANCH);

        ContainerSupervisor.Drained drained = world.supervisor.drain(Duration.ZERO);

        assertThat(drained).isEqualTo(new ContainerSupervisor.Drained(0, 1));
        Job job = job(id);
        assertThat(job.state()).isEqualTo(JobState.INTERRUPTED);
        assertThat(job.containerId()).isEmpty();
        assertThat(job.leaseUntil()).isEmpty();
        assertThat(world.podman.kills).containsExactly(ContainerSupervisor.containerName(id));
        assertThat(world.podman.exists(ContainerSupervisor.containerName(id))).isFalse();
        assertThat(events(EventTypes.JOB_INTERRUPTED)).hasSize(1);
        assertThat(events(EventTypes.JOB_INTERRUPTED).get(0).jobId()).hasValue(id);
        assertThat(events(EventTypes.JOB_INTERRUPTED).get(0).detailJson()).get().asString().contains("shutdown");
    }

    @Test
    void anInterruptedJobConsumesNoAttemptAndRunsAgainAfterTheNextStart() {
        world.podman.script = (spec, workspace, jobDir) -> Exit.RUNNING;
        String id = world.launchAuthor(BUG, BRANCH);
        world.supervisor.drain(Duration.ZERO);

        assertThat(job(id).attempt()).isEqualTo(1);
        world.restart();
        ContainerSupervisor.Recovered recovered = world.supervisor.recover(false);

        assertThat(recovered.requeued()).isEqualTo(1);
        assertThat(job(id).state()).isEqualTo(JobState.QUEUED);
        assertThat(job(id).attempt()).isEqualTo(1);
        assertThat(world.home.resolve("worktrees").resolve(id)).doesNotExist();
    }

    @Test
    void theDrainWaitsForTheGracePeriodBeforeItKills() {
        world.podman.script = (spec, workspace, jobDir) -> Exit.RUNNING;
        world.launchAuthor(BUG, BRANCH);
        long start = System.nanoTime();

        ContainerSupervisor.Drained drained = world.supervisor.drain(Duration.ofMillis(400));

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(350));
        assertThat(drained.interrupted()).isEqualTo(1);
    }

    @Test
    void aJobThatFinishesWithinTheGraceIsReapedAsUsualAndNotInterrupted() {
        world.podman.script = RecoveryWorld.authorCommits(BUG);
        String id = world.launchAuthor(BUG, BRANCH);

        ContainerSupervisor.Drained drained = world.supervisor.drain(Duration.ofSeconds(5));

        assertThat(drained).isEqualTo(new ContainerSupervisor.Drained(1, 0));
        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(world.podman.kills).isEmpty();
        assertThat(events(EventTypes.JOB_INTERRUPTED)).isEmpty();
    }

    @Test
    void everyRunningJobIsInterruptedAndOtherJobsAreLeftAlone() {
        world.podman.script = (spec, workspace, jobDir) -> Exit.RUNNING;
        String first = world.launchAuthor(BUG, BRANCH);
        String second = world.launchAuthor("JDK-8212346", BRANCH);
        String queued = world.nextJobId();
        world.store.run(Durability.NORMAL, w -> w.insertJob(new NewJob(queued, BUG, JobKind.REVIEW, "fp-" + queued)));

        ContainerSupervisor.Drained drained = world.supervisor.drain(Duration.ZERO);

        assertThat(drained.interrupted()).isEqualTo(2);
        assertThat(job(first).state()).isEqualTo(JobState.INTERRUPTED);
        assertThat(job(second).state()).isEqualTo(JobState.INTERRUPTED);
        assertThat(job(queued).state()).isEqualTo(JobState.QUEUED);
    }

    @Test
    void aDrainWithoutRunningJobsReturnsAtOnce() {
        long start = System.nanoTime();

        ContainerSupervisor.Drained drained = world.supervisor.drain(Duration.ofSeconds(30));

        assertThat(drained).isEqualTo(new ContainerSupervisor.Drained(0, 0));
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    }

    // ---- no new launches

    @Test
    void noJobIsLaunchedOnceTheDrainBegan() {
        world.supervisor.drain(Duration.ZERO);
        String id = world.nextJobId();
        world.store.run(Durability.NORMAL, w -> w.insertJob(new NewJob(id, BUG, JobKind.AUTHOR, "fp-" + id)));
        JobInput input = JobInput.of(id, JobKind.AUTHOR, BUG, 1, 2, 90, world.baseSha).withBranch(BRANCH, world.baseSha);

        LaunchResult result = world.supervisor.launch(LaunchRequest.agent(input, new WorktreeBase.BaseTip()));

        assertThat(result).isEqualTo(LaunchResult.NOT_QUEUED);
        assertThat(job(id).state()).isEqualTo(JobState.QUEUED);
        assertThat(world.podman.runs).isEmpty();
    }

    @Test
    void theRecoveryPassOfTheNextStartLaunchesAgain() {
        world.supervisor.drain(Duration.ZERO);

        world.supervisor.recover(false);

        world.podman.script = (spec, workspace, jobDir) -> Exit.RUNNING;
        assertThat(world.launchAuthor(BUG, BRANCH)).isNotNull();
    }
}
