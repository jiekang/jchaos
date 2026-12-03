package jchaos.stage;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import jchaos.fakes.GitFixture;
import jchaos.fakes.MutableClock;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.store.Candidate;
import jchaos.store.EventTypes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The stage lifecycle of phase 3 (WP3.6) in one process: the real store, git mirror, scanner, watcher, dispatcher,
 * container supervisor, publication loop and gateway, over a fixture upstream, with GitHub as WireMock and the containers as
 * {@link ScriptedTriagePodman} (the rootless Podman run of the same scenario is {@code jchaos.e2e.stage.StageE2eTest}).
 */
class StageLifecycleTest {

    private static final Duration PATIENCE = Duration.ofSeconds(30);

    @TempDir
    Path tmp;

    private MutableClock clock;
    private StageWorld world;

    @BeforeEach
    void setUp() {
        GitFixture.assumeGit();
        clock = new MutableClock(Instant.parse("2026-12-02T12:00:00Z"));
        world = StageWorld.create(tmp, clock, Map.of(), Duration.ZERO, (runner, secrets) -> new ScriptedTriagePodman(clock));
    }

    @AfterEach
    void tearDown() {
        if (world != null) {
            world.close();
        }
    }

    @Test
    void aNormalStageDayMeetsEveryPhaseThreeAcceptanceCriterion() {
        world.runOneStageDay(PATIENCE);

        StageAcceptance.verify(world);
    }

    @Test
    void aSecondScanOfTheSameUpstreamCreatesNoCandidateAndNoJob() {
        world.runOneStageDay(PATIENCE);
        int candidates = world.candidates().size();
        int jobs = world.allJobs().size();

        world.scan();
        world.runJobsToEnd(PATIENCE);

        assertThat(world.candidates()).hasSize(candidates);
        assertThat(world.allJobs()).hasSize(jobs);
        assertThat(world.events(EventTypes.CANDIDATE_CREATED)).hasSize(candidates);
        assertThat(world.stageBlocked()).isEmpty();
    }

    @Test
    void aNewUpstreamCommitGetsExactlyOneCandidateAndOneTriageJobOnTheNextScan() {
        world.runOneStageDay(PATIENCE);

        world.pushUpstream("9000020: Late accepted change", "2026-12-02T09:00:00Z");
        world.scan();
        world.runJobsToEnd(PATIENCE);

        assertThat(world.candidates()).hasSize(StageWorld.BUGS.size() + 1);
        Candidate late = world.candidate("JDK-9000020");
        assertThat(world.jobsOf(late.bugId())).singleElement().satisfies(job -> {
            assertThat(job.kind()).isEqualTo(JobKind.TRIAGE);
            assertThat(job.state()).isEqualTo(JobState.SUCCEEDED);
        });
        for (String bug : StageWorld.BUGS) {
            assertThat(world.jobsOf(bug)).as(bug + " is not triaged again").hasSize(1);
        }
        assertThat(world.allJobs()).allMatch(job -> job.kind() == JobKind.TRIAGE);
    }

    @Test
    void aSecondCommitOfTheSameBugIsReportedAndCreatesNoCandidate() {
        world.runOneStageDay(PATIENCE);

        world.pushUpstream("9000001: Accepted change, second part", "2026-12-02T09:00:00Z");
        world.scan();
        world.runJobsToEnd(PATIENCE);

        assertThat(world.candidates()).hasSize(StageWorld.BUGS.size());
        assertThat(world.events(EventTypes.DUPLICATE_BUG_COMMIT)).hasSize(1);
        assertThat(world.allJobs()).hasSize(StageWorld.BUGS.size());
    }

    @Test
    void theWholeStageLifecycleNeverAsksForACodeWrite() {
        world.runOneStageDay(PATIENCE);
        world.pushUpstream("9000020: Late accepted change", "2026-12-02T09:00:00Z");
        world.scan();
        world.runJobsToEnd(PATIENCE);
        world.watch();
        world.publish();
        world.watch();

        assertThat(world.stageBlocked()).isEmpty();
        assertThat(world.github.unrouted()).isEmpty();
        assertThat(world.github.requests()).noneMatch(r -> r.contains("/git/") || r.contains("/pulls/") || r.contains("/merges"));
    }
}
