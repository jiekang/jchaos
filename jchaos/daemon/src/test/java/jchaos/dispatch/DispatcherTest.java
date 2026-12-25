package jchaos.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import jchaos.config.JchaosConfig;
import jchaos.fakes.MutableClock;
import jchaos.fakes.RecordingPodman;
import jchaos.fakes.TestConfig;
import jchaos.git.WorktreeBase;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.Ulid;
import jchaos.ops.CommandConsumer;
import jchaos.ops.CommandFiles;
import jchaos.ops.DiskGuard;
import jchaos.ops.OperatorCommand;
import jchaos.result.JobInput;
import jchaos.scan.DailyScheduler;
import jchaos.store.CandidatePatch;
import jchaos.store.CandidatePrerequisite;
import jchaos.store.Durability;
import jchaos.store.EventTypes;
import jchaos.store.JobPatch;
import jchaos.store.NewCandidate;
import jchaos.store.NewJob;
import jchaos.store.SqliteStateStore;
import jchaos.store.SyncKeys;
import jchaos.supervisor.ContainerSupervisor;
import jchaos.supervisor.LaunchRequest;
import jchaos.supervisor.LaunchResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The {@link Dispatcher} loop on a real SQLite store, a real {@link CommandConsumer} and a supervisor that
 * records the launches instead of starting containers.
 */
class DispatcherTest {

    private static final Instant T0 = Instant.parse("2026-03-01T10:00:00Z");
    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";

    @TempDir
    Path home;

    MutableClock clock;
    SqliteStateStore store;
    JchaosConfig config;
    RecordingSupervisor supervisor;
    Dispatcher dispatcher;
    List<String> order;
    Ulid ulid;
    int bugs;

    /** A supervisor whose {@code launch} moves the job to {@code RUNNING} and remembers the request. */
    static final class RecordingSupervisor extends ContainerSupervisor {

        final List<LaunchRequest> launched = new ArrayList<>();
        final Set<String> failing = new HashSet<>();
        private final SqliteStateStore store;
        private final List<String> order;
        private final Instant when;

        RecordingSupervisor(SqliteStateStore store, JchaosConfig config, MutableClock clock, List<String> order) {
            super(null, null, null, null, config, null, clock);
            this.store = store;
            this.order = order;
            this.when = clock.instant();
        }

        @Override
        public synchronized LaunchResult launch(LaunchRequest request) {
            String jobId = request.input().jobId();
            if (failing.contains(jobId)) {
                throw new IllegalStateException("the mirror is down");
            }
            boolean moved = store.write(
                    Durability.FULL,
                    writer -> writer.transitionJob(jobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING).setStartedAt(when)));
            if (!moved) {
                return LaunchResult.NOT_QUEUED;
            }
            launched.add(request);
            order.add("launch " + jobId);
            return LaunchResult.STARTED;
        }

        @Override
        public synchronized void tick() {
            order.add("supervisor");
        }

        List<String> launchedIds() {
            return launched.stream().map(r -> r.input().jobId()).toList();
        }
    }

    static final class NoScan extends DailyScheduler {
        @Override
        public synchronized void scanNow() {}
    }

    @BeforeEach
    void setUp() {
        clock = new MutableClock(T0);
        ulid = new Ulid(clock);
        order = new ArrayList<>();
        build(Map.of("jchaos.mode", "production"));
    }

    @AfterEach
    void close() {
        store.close();
    }

    private void build(Map<String, String> overrides) {
        if (store != null) {
            store.close();
        }
        config = TestConfig.of(home, overrides);
        store = SqliteStateStore.open(home.resolve("state.db"), clock);
        supervisor = new RecordingSupervisor(store, config, clock, order);
        dispatcher = dispatcher(triagePlanner());
    }

    /** A planner that plans {@code triage}, which needs none of the collaborators of the other kinds. */
    private ProductionLaunchPlanner triagePlanner() {
        return new ProductionLaunchPlanner(config, null, null, null, null, null, 8);
    }

    private Dispatcher dispatcher(LaunchPlanner planner) {
        CommandConsumer consumer = new CommandConsumer(
                store, config, clock, new RecordingPodman().client(), new NoScan(), new DiskGuard(store, null), null) {
            @Override
            public synchronized int processPending() {
                order.add("commands");
                return super.processPending();
            }
        };
        return new Dispatcher(store, config, clock, supervisor, consumer, planner);
    }

    /** Plans every kind but {@code release}, so the rules can be seen at work for author, review and fix. */
    private static LaunchPlanner planEverything() {
        return (job, candidate) -> Optional.of(LaunchRequest.agent(
                JobInput.of(job.jobId(), job.kind(), job.bugId(), job.attempt(), 1, 30, SHA),
                new WorktreeBase.BaseTip()));
    }

    // ---- seeding

    private String bug() {
        return "JDK-%07d".formatted(8_000_000 + ++bugs);
    }

    private String candidate(CandidateStatus status, boolean security) {
        String bug = bug();
        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate(bug, "title of " + bug, SHA));
            CandidatePatch patch = CandidatePatch.status(status).setSecurity(security);
            if (EnumSet.of(CandidateStatus.PR_OPEN, CandidateStatus.REVIEWING, CandidateStatus.FIXING, CandidateStatus.MERGING)
                    .contains(status)) {
                patch.setPrNumber(100 + bugs);
            }
            writer.updateCandidate(bug, Optional.empty(), patch);
        });
        clock.advance(Duration.ofSeconds(1));
        return bug;
    }

    private String candidate() {
        return candidate(CandidateStatus.QUEUED, false);
    }

    private String job(String bug, JobKind kind) {
        String id = ulid.next();
        store.run(Durability.NORMAL, writer -> writer.insertJob(new NewJob(id, bug, kind, "fp-" + id)));
        return id;
    }

    private String queueTriage() {
        return job(candidate(), JobKind.TRIAGE);
    }

    private void finish(String jobId) {
        store.run(Durability.NORMAL, writer -> writer.transitionJob(
                jobId, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setFinishedAt(clock.instant())));
    }

    private JobState state(String jobId) {
        return store.job(jobId).orElseThrow().state();
    }

    // ---- stage mode

    @Test
    void stageModeLaunchesOnlyTriageJobs() {
        build(Map.of());
        assertThat(config.mode().wire()).isEqualTo("stage");
        dispatcher = dispatcher(planEverything());
        String author = job(candidate(), JobKind.AUTHOR);
        String review = job(candidate(), JobKind.REVIEW);
        String triage = queueTriage();

        assertThat(dispatcher.dispatch()).containsExactly(triage);
        assertThat(state(author)).isEqualTo(JobState.QUEUED);
        assertThat(state(review)).isEqualTo(JobState.QUEUED);
    }

    @Test
    void productionModeLaunchesTheOtherKindsToo() {
        dispatcher = dispatcher(planEverything());
        String author = job(candidate(), JobKind.AUTHOR);
        String fix = job(candidate(), JobKind.FIX);
        String triage = queueTriage();

        assertThat(dispatcher.dispatch()).containsExactly(fix, triage, author);
    }

    // ---- planning

    @Test
    void aJobThatCannotBePlannedStaysQueuedAndTheOthersStillLaunch() {
        ProductionLaunchPlanner planner = triagePlanner();
        dispatcher = dispatcher((job, candidate) ->
                job.kind() == JobKind.TRIAGE ? planner.plan(job, candidate) : Optional.empty());
        String review = job(candidate(), JobKind.REVIEW);
        String author = job(candidate(), JobKind.AUTHOR);
        String triage = queueTriage();

        assertThat(dispatcher.dispatch()).containsExactly(triage);
        assertThat(state(review)).isEqualTo(JobState.QUEUED);
        assertThat(state(author)).isEqualTo(JobState.QUEUED);
    }

    @Test
    void theTriageRequestCarriesTheCandidateAndTheConfiguration() {
        String bug = candidate();
        String triage = job(bug, JobKind.TRIAGE);

        assertThat(dispatcher.dispatch()).containsExactly(triage);

        LaunchRequest request = supervisor.launched.get(0);
        assertThat(request.base()).isInstanceOf(WorktreeBase.BaseTip.class);
        assertThat(request.files()).isEmpty();
        assertThat(request.release()).isEmpty();
        JobInput input = request.input();
        assertThat(input.jobId()).isEqualTo(triage);
        assertThat(input.kind()).isEqualTo(JobKind.TRIAGE);
        assertThat(input.bugId()).isEqualTo(bug);
        assertThat(input.attempt()).isEqualTo(1);
        assertThat(input.upstreamCommit()).isEqualTo(SHA);
        assertThat(input.buildJobs()).isEqualTo(JchaosConfig.effectiveBuildJobs(config.limits(), 8));
        assertThat(input.timeoutMin())
                .isEqualTo((int) JchaosConfig.timeoutOf(config.timeout(), JobKind.TRIAGE).toMinutes());
    }

    @Test
    void aLaunchThatFailsLeavesTheJobQueuedAndTheOthersLaunch() {
        String first = queueTriage();
        String second = queueTriage();
        supervisor.failing.add(first);

        assertThat(dispatcher.dispatch()).containsExactly(second);
        assertThat(state(first)).isEqualTo(JobState.QUEUED);
        assertThat(state(second)).isEqualTo(JobState.RUNNING);
    }

    @Test
    void aLaunchThatReportsNotQueuedIsNotCountedAsStarted() {
        String triage = queueTriage();
        // The job leaves QUEUED between the read and the launch.
        store.run(Durability.NORMAL, writer -> writer.transitionJob(
                triage, JobState.QUEUED, JobPatch.to(JobState.CANCELLED).setFinishedAt(clock.instant())));

        assertThat(dispatcher.dispatch()).isEmpty();
        assertThat(supervisor.launched).isEmpty();
    }

    @Test
    void anEmptyQueueLaunchesNothing() {
        assertThat(dispatcher.dispatch()).isEmpty();
    }

    // ---- rule 2

    @Test
    void theTriageCapAllowsTwoOfFiveQueuedJobs() {
        List<String> queued = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            queued.add(queueTriage());
        }

        assertThat(dispatcher.dispatch()).containsExactly(queued.get(0), queued.get(1));
        assertThat(dispatcher.dispatch()).isEmpty();

        finish(queued.get(0));
        assertThat(dispatcher.dispatch()).containsExactly(queued.get(2));
    }

    @Test
    void maxContainersLimitsTheTotal() {
        build(Map.of("jchaos.mode", "production", "jchaos.limits.max-containers", "1"));
        String first = queueTriage();
        queueTriage();

        assertThat(dispatcher.dispatch()).containsExactly(first);
        assertThat(dispatcher.dispatch()).isEmpty();
    }

    @Test
    void theRunningJobsOfTheDatabaseCountAgainstTheCap() {
        String running = queueTriage();
        assertThat(dispatcher.dispatch()).containsExactly(running);
        String second = queueTriage();
        String third = queueTriage();

        // A new Dispatcher, as after a restart: the count comes from the rows, not from memory.
        dispatcher = dispatcher(triagePlanner());
        assertThat(dispatcher.dispatch()).containsExactly(second);
        assertThat(state(third)).isEqualTo(JobState.QUEUED);
    }

    // ---- rule 3

    @Test
    void aBugStartsOneJobAtATime() {
        dispatcher = dispatcher(planEverything());
        String bug = candidate();
        String author = job(bug, JobKind.AUTHOR);
        String review = job(bug, JobKind.REVIEW);

        assertThat(dispatcher.dispatch()).containsExactly(review);
        assertThat(state(author)).isEqualTo(JobState.QUEUED);
        assertThat(dispatcher.dispatch()).isEmpty();

        finish(review);
        assertThat(dispatcher.dispatch()).containsExactly(author);
    }

    // ---- rule 4

    @Test
    void aPrerequisiteTakesTheSecurityPriorityOfItsDependent() {
        build(Map.of("jchaos.mode", "production", "jchaos.limits.max-containers", "1"));
        String ordinary = candidate();
        String prerequisite = candidate();
        String dependent = candidate(CandidateStatus.BLOCKED, true);
        store.run(Durability.NORMAL, writer -> writer.addPrerequisite(
                new CandidatePrerequisite(dependent, prerequisite, SHA)));
        String ordinaryJob = job(ordinary, JobKind.TRIAGE);
        String prerequisiteJob = job(prerequisite, JobKind.TRIAGE);

        assertThat(dispatcher.dispatch()).containsExactly(prerequisiteJob);
        assertThat(state(ordinaryJob)).isEqualTo(JobState.QUEUED);
    }

    @Test
    void thePriorityInheritedThroughAChainOfPrerequisites() {
        build(Map.of("jchaos.mode", "production", "jchaos.limits.max-containers", "1"));
        String ordinary = candidate();
        String deep = candidate();
        String middle = candidate(CandidateStatus.BLOCKED, false);
        String top = candidate(CandidateStatus.BLOCKED, true);
        store.run(Durability.NORMAL, writer -> {
            writer.addPrerequisite(new CandidatePrerequisite(top, middle, SHA));
            writer.addPrerequisite(new CandidatePrerequisite(middle, deep, SHA));
        });
        job(ordinary, JobKind.TRIAGE);
        String deepJob = job(deep, JobKind.TRIAGE);

        assertThat(dispatcher.dispatch()).containsExactly(deepJob);
    }

    @Test
    void aSecurityTriageJobGoesBeforeAnOlderOrdinaryOne() {
        build(Map.of("jchaos.mode", "production", "jchaos.limits.max-containers", "1"));
        queueTriage();
        String security = job(candidate(CandidateStatus.QUEUED, true), JobKind.TRIAGE);

        assertThat(dispatcher.dispatch()).containsExactly(security);
    }

    // ---- rule 5

    @Test
    void aJobInBackoffWaitsForItsNotBefore() {
        String triage = queueTriage();
        Instant until = clock.instant().plus(Duration.ofMinutes(10));
        store.run(Durability.NORMAL, writer -> writer.transitionJob(
                triage, JobState.QUEUED, JobPatch.to(JobState.QUEUED).setNotBefore(until)));

        assertThat(dispatcher.dispatch()).isEmpty();
        clock.advance(Duration.ofMinutes(9));
        assertThat(dispatcher.dispatch()).isEmpty();
        clock.advance(Duration.ofMinutes(1));
        assertThat(dispatcher.dispatch()).containsExactly(triage);
    }

    // ---- rule 6

    @Test
    void theOpenPrCeilingHoldsAuthorsButNotSecurityAuthors() {
        build(Map.of("jchaos.mode", "production", "jchaos.limits.max-open-prs", "2"));
        dispatcher = dispatcher(planEverything());
        candidate(CandidateStatus.REVIEWING, false);
        candidate(CandidateStatus.MERGING, false);
        String ordinary = job(candidate(), JobKind.AUTHOR);
        String security = job(candidate(CandidateStatus.QUEUED, true), JobKind.AUTHOR);

        assertThat(dispatcher.dispatch()).containsExactly(security);
        assertThat(state(ordinary)).isEqualTo(JobState.QUEUED);
    }

    @Test
    void theCeilingCountsPrOpenReviewingFixingAndMergingOnly() {
        build(Map.of("jchaos.mode", "production", "jchaos.limits.max-open-prs", "4"));
        dispatcher = dispatcher(planEverything());
        candidate(CandidateStatus.PR_OPEN, false);
        candidate(CandidateStatus.REVIEWING, false);
        candidate(CandidateStatus.FIXING, false);
        candidate(CandidateStatus.AUTHORING, false);
        candidate(CandidateStatus.MERGED, false);
        candidate(CandidateStatus.CLOSED, false);
        String author = job(candidate(), JobKind.AUTHOR);

        // Three PRs are open: one more author may start.
        assertThat(dispatcher.dispatch()).containsExactly(author);
    }

    @Test
    void theCeilingDoesNotHoldReviewFixOrTriage() {
        build(Map.of("jchaos.mode", "production", "jchaos.limits.max-open-prs", "1"));
        dispatcher = dispatcher(planEverything());
        candidate(CandidateStatus.PR_OPEN, false);
        String review = job(candidate(), JobKind.REVIEW);
        String fix = job(candidate(), JobKind.FIX);
        String triage = queueTriage();
        String author = job(candidate(), JobKind.AUTHOR);

        assertThat(dispatcher.dispatch()).containsExactly(fix, review, triage);
        assertThat(state(author)).isEqualTo(JobState.QUEUED);
    }

    // ---- disk guard (architecture 9)

    @Test
    void noJobStartsWhileTheFreeSpaceIsBelowMinFreeGbAndItStartsWhenThereIsEnough() {
        build(Map.of("jchaos.mode", "production", "jchaos.limits.min-free-gb", String.valueOf(Integer.MAX_VALUE)));
        String triage = queueTriage();

        assertThat(dispatcher.dispatch()).isEmpty();
        assertThat(state(triage)).isEqualTo(JobState.QUEUED);

        build(Map.of("jchaos.mode", "production", "jchaos.limits.min-free-gb", "0"));
        assertThat(dispatcher.dispatch()).containsExactly(triage);
    }

    // ---- rule 1 through the loop

    @Test
    void thePauseFileStopsDispatchingUntilItIsRemoved() throws IOException {
        String triage = queueTriage();
        Path pause = CommandFiles.pauseFile(home);
        Files.createFile(pause);

        assertThat(dispatcher.dispatch()).isEmpty();
        assertThat(state(triage)).isEqualTo(JobState.QUEUED);

        Files.delete(pause);
        assertThat(dispatcher.dispatch()).containsExactly(triage);

        // one event per change of the file, not one per tick
        assertThat(store.eventsByType(EventTypes.PAUSED, 0, 10))
                .singleElement()
                .satisfies(e -> assertThat(e.detailJson().orElseThrow()).contains("\"source\":\"file\""));
        assertThat(store.eventsByType(EventTypes.RESUMED, 0, 10))
                .singleElement()
                .satisfies(e -> assertThat(e.detailJson().orElseThrow()).contains("\"source\":\"file\""));
        assertThat(store.syncState(SyncKeys.PAUSE_FILE_SEEN)).contains("false");
    }

    @Test
    void theDispatchPausedKeyStopsDispatching() {
        String triage = queueTriage();
        store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.DISPATCH_PAUSED, "true"));
        assertThat(dispatcher.dispatch()).isEmpty();

        store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.DISPATCH_PAUSED, "false"));
        assertThat(dispatcher.dispatch()).containsExactly(triage);
    }

    @Test
    void dispatchPausedUntilStopsDispatchingUntilTheClockPassesIt() {
        String triage = queueTriage();
        Instant until = clock.instant().plus(Duration.ofMinutes(30));
        store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.DISPATCH_PAUSED_UNTIL, until.toString()));

        assertThat(dispatcher.dispatch()).isEmpty();
        assertThat(store.eventsByType(EventTypes.RESUMED, 0, 10)).isEmpty();
        clock.advance(Duration.ofMinutes(31));
        assertThat(dispatcher.dispatch()).containsExactly(triage);

        assertThat(store.syncState(SyncKeys.DISPATCH_PAUSED_UNTIL)).isEmpty();
        assertThat(store.eventsByType(EventTypes.RESUMED, 0, 10))
                .singleElement()
                .satisfies(e -> assertThat(e.detailJson().orElseThrow()).contains("\"source\":\"bob_outage\""));
    }

    // ---- the tick

    @Test
    void aTickConsumesCommandsThenRunsTheSupervisorThenLaunches() {
        String triage = queueTriage();

        dispatcher.tick();

        assertThat(order).containsExactly("commands", "supervisor", "launch " + triage);
    }

    @Test
    void thePauseCommandOfATickStopsTheDispatchOfThatSameTick() throws IOException {
        String triage = queueTriage();
        CommandFiles.write(home, clock, OperatorCommand.Name.PAUSE, Map.of());

        dispatcher.tick();

        assertThat(store.syncState(SyncKeys.DISPATCH_PAUSED)).contains("true");
        assertThat(supervisor.launched).isEmpty();
        assertThat(state(triage)).isEqualTo(JobState.QUEUED);

        clock.advance(Duration.ofSeconds(1));
        CommandFiles.write(home, clock, OperatorCommand.Name.RESUME, Map.of());
        dispatcher.tick();

        assertThat(store.syncState(SyncKeys.DISPATCH_PAUSED)).contains("false");
        assertThat(supervisor.launchedIds()).containsExactly(triage);
    }

    @Test
    void aFailingStepDoesNotStopTheNextOne() {
        queueTriage();
        List<String> steps = new ArrayList<>();
        CommandConsumer failing = new CommandConsumer(
                store, config, clock, new RecordingPodman().client(), new NoScan(), new DiskGuard(store, null), null) {
            @Override
            public synchronized int processPending() {
                steps.add("commands");
                throw new IllegalStateException("boom");
            }
        };
        Dispatcher broken = new Dispatcher(store, config, clock, supervisor, failing, triagePlanner());

        broken.tick();

        assertThat(steps).containsExactly("commands");
        assertThat(order).contains("supervisor");
        assertThat(supervisor.launched).hasSize(1);
    }
}
