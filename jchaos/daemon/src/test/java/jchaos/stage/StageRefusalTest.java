package jchaos.stage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import jchaos.config.EnvSecrets;
import jchaos.config.JchaosConfig;
import jchaos.config.Mode;
import jchaos.dispatch.DefaultLaunchPlanner;
import jchaos.dispatch.DispatchRules;
import jchaos.dispatch.Dispatcher;
import jchaos.dispatch.LaunchPlanner;
import jchaos.fakes.MutableClock;
import jchaos.fakes.RecordingPodman;
import jchaos.fakes.TestConfig;
import jchaos.git.WorktreeBase;
import jchaos.github.DefaultGitHubGateway;
import jchaos.github.GatewayOperation;
import jchaos.github.GitHubGateway;
import jchaos.github.Labels;
import jchaos.github.Markers;
import jchaos.github.OpContext;
import jchaos.github.ReviewEvent;
import jchaos.github.StageModeException;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.Ulid;
import jchaos.ops.CommandConsumer;
import jchaos.ops.DiskGuard;
import jchaos.result.JobInput;
import jchaos.scan.DailyScheduler;
import jchaos.store.CandidatePatch;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.JobPatch;
import jchaos.store.NewCandidate;
import jchaos.store.NewJob;
import jchaos.store.SqliteStateStore;
import jchaos.supervisor.ContainerSupervisor;
import jchaos.supervisor.LaunchRequest;
import jchaos.supervisor.LaunchResult;
import jchaos.watch.LedgerWatcher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Architecture 3.5.4: stage mode is refused three times over, <b>independently</b>. Each layer is tested with the
 * other two out of the way, so that a layer that stopped refusing could not be hidden by the next one:
 *
 * <ol>
 *   <li>the watcher, with a gateway in <em>production</em> mode (the gateway cannot be what stops it);
 *   <li>the dispatcher, with no gateway at all and a planner that would plan every kind of job;
 *   <li>the gateway, called directly, with no watcher or dispatcher in front of it.
 * </ol>
 */
class StageRefusalTest {

    private static final Instant T0 = Instant.parse("2026-12-02T12:00:00Z");
    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
    private static final String KEY_GITHUB = "ghp_refusal-test-key-not-a-secret";

    @TempDir
    Path tmp;

    private MutableClock clock;
    private int bugs;

    @BeforeEach
    void setUpClock() {
        clock = new MutableClock(T0);
    }

    private JchaosConfig config(Path home, Mode mode) {
        return TestConfig.of(home, Map.of(
                "jchaos.mode", mode.wire(),
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master"));
    }

    private SqliteStateStore store(Path home) throws IOException {
        return SqliteStateStore.open(Files.createDirectories(home).resolve("state.db"), clock);
    }

    private String candidate(SqliteStateStore store, CandidateStatus status, boolean security) {
        String bug = "JDK-%07d".formatted(8_100_000 + ++bugs);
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

    private String job(SqliteStateStore store, String bug, JobKind kind) {
        String id = new Ulid(clock).next();
        store.run(Durability.NORMAL, writer -> writer.insertJob(new NewJob(id, bug, kind, "fp-" + id)));
        return id;
    }

    // ---- layer 1

    /**
     * The watcher never promotes, never authors, never reviews. Its gateway is in <em>production</em> mode against a
     * GitHub that would accept anything, so any refusal seen here is the watcher's own. (The watcher has no
     * production-mode transitions for T2 to T9 yet; WP4.3 adds them. The control that exists today is that an
     * accepted triage is {@code queued} in production mode and {@code staged} in stage mode.)
     */
    @Nested
    class WatcherLayer {

        /** A watcher over a store, with a recording gateway that is always in production mode. */
        final class Rig implements AutoCloseable {
            final SqliteStateStore store;
            final FakeGitHub github = new FakeGitHub();
            final List<String> gatewayCalls = new ArrayList<>();
            final LedgerWatcher watcher;

            Rig(Path home, Mode watcherMode) throws IOException {
                store = store(home);
                DefaultGitHubGateway real = new DefaultGitHubGateway(
                        config(home, Mode.PRODUCTION),
                        new EnvSecrets(Map.of("GITHUB_API_KEY", KEY_GITHUB)),
                        store,
                        clock,
                        URI.create(github.baseUrl()),
                        HttpClient.newHttpClient(),
                        Duration.ofSeconds(10),
                        Duration.ZERO,
                        d -> {});
                GitHubGateway recording = (GitHubGateway) Proxy.newProxyInstance(
                        GitHubGateway.class.getClassLoader(), new Class<?>[] {GitHubGateway.class}, (proxy, method, args) -> {
                            gatewayCalls.add(method.getName());
                            try {
                                return method.invoke(real, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
                watcher = new LedgerWatcher(store, recording, config(home, watcherMode), clock);
            }

            @Override
            public void close() {
                store.close();
                github.close();
            }
        }

        private void acceptedTriage(SqliteStateStore store, String bug) {
            // The watcher inserts a triage job with this fingerprint unless one exists, and reads the latest one.
            String jobId = new Ulid(clock).next();
            store.run(Durability.NORMAL, writer -> writer.insertJob(new NewJob(jobId, bug, JobKind.TRIAGE, bug + SHA)));
            String result =
                    "{\"schema\":\"jchaos.result.v1\",\"kind\":\"triage\",\"bug_id\":\"%s\",\"outcome\":\"ACCEPT\",\"security\":false,\"summary\":\"fine\"}"
                            .formatted(bug);
            store.run(Durability.NORMAL, writer -> {
                writer.transitionJob(jobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
                writer.transitionJob(jobId, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson(result));
            });
        }

        @Test
        void anAcceptedTriageIsStagedInStageModeAndQueuedInProductionMode() throws Exception {
            try (Rig stage = new Rig(tmp.resolve("stage"), Mode.STAGE);
                    Rig production = new Rig(tmp.resolve("production"), Mode.PRODUCTION)) {
                String stageBug = candidate(stage.store, CandidateStatus.DISCOVERED, false);
                String productionBug = candidate(production.store, CandidateStatus.DISCOVERED, false);
                acceptedTriage(stage.store, stageBug);
                acceptedTriage(production.store, productionBug);

                stage.watcher.tick();
                production.watcher.tick();

                assertThat(production.store.candidate(productionBug).orElseThrow().status())
                        .as("the control: the same watcher code in production mode")
                        .isEqualTo(CandidateStatus.AUTHORING);
                assertThat(stage.store.candidate(stageBug).orElseThrow().status()).isEqualTo(CandidateStatus.STAGED);
                assertThat(stage.store.eventsByType(EventTypes.STATUS_CHANGED, 0, 10))
                        .singleElement()
                        .satisfies(event -> assertThat(event.detailJson().orElseThrow())
                                .contains("\"to\":\"staged\"")
                                .contains("triage_accepted_stage_mode"));
            }
        }

        @Test
        void aStageWatcherCreatesNoJobBeyondTriageAndMovesNoCandidateOnFromItsStatus() throws Exception {
            try (Rig rig = new Rig(tmp.resolve("stage"), Mode.STAGE)) {
                Map<String, CandidateStatus> seeded = new LinkedHashMap<>();
                for (CandidateStatus status : List.of(
                        CandidateStatus.STAGED,
                        CandidateStatus.QUEUED,
                        CandidateStatus.PR_OPEN,
                        CandidateStatus.REVIEWING,
                        CandidateStatus.FIXING,
                        CandidateStatus.MERGING,
                        CandidateStatus.BLOCKED,
                        CandidateStatus.EXCLUDED)) {
                    seeded.put(candidate(rig.store, status, false), status);
                }
                seeded.put(candidate(rig.store, CandidateStatus.STAGED, true), CandidateStatus.STAGED);

                for (int i = 0; i < 5; i++) {
                    rig.watcher.tick();
                    clock.advance(Duration.ofMinutes(1));
                }

                seeded.forEach((bug, status) ->
                        assertThat(rig.store.candidate(bug).orElseThrow().status()).as(bug).isEqualTo(status));
                assertThat(rig.store.jobsByState(EnumSet.allOf(JobState.class)))
                        .as("none of the jobs of T2 to T9")
                        .noneMatch(job -> job.kind() != JobKind.TRIAGE);
                assertThat(rig.store.eventsByType(EventTypes.STATUS_CHANGED, 0, 100)).isEmpty();
                assertThat(rig.store.eventsByType(EventTypes.JOB_QUEUED, 0, 100)).isEmpty();
            }
        }

        @Test
        void aStageWatcherAsksTheGatewayForNoCodeWrite() throws Exception {
            try (Rig rig = new Rig(tmp.resolve("stage"), Mode.STAGE)) {
                candidate(rig.store, CandidateStatus.STAGED, false);
                candidate(rig.store, CandidateStatus.PR_OPEN, false);

                for (int i = 0; i < 3; i++) {
                    rig.watcher.tick();
                }

                Set<String> codeWrites = new HashSet<>(List.of(
                        "pushBranch", "pushTag", "deleteBranch", "ensurePull", "updatePull", "closePull",
                        "setPullLabels", "postReview", "mergePull", "updateBranch"));
                Set<String> declared = new HashSet<>();
                Arrays.stream(GitHubGateway.class.getMethods()).map(Method::getName).forEach(declared::add);
                assertThat(declared).as("the names above are the gateway's own").containsAll(codeWrites);

                assertThat(rig.gatewayCalls).isNotEmpty().doesNotContainAnyElementsOf(codeWrites);
                assertThat(rig.github.writes()).as("the production-mode gateway sent no write").isEmpty();
                assertThat(rig.store.eventsByType(EventTypes.STAGE_BLOCKED, 0, 10)).isEmpty();
            }
        }
    }

    // ---- layer 2

    /**
     * The dispatcher launches only triage jobs in stage mode. There is no gateway here, and the planner would plan
     * every kind, so the only thing between a queued author job and a container is {@link DispatchRules#modeAllows}.
     */
    @Nested
    class DispatcherLayer {

        /** A supervisor whose {@code launch} moves the job to RUNNING and remembers the request; no container. */
        final class RecordingSupervisor extends ContainerSupervisor {
            final List<LaunchRequest> launched = new ArrayList<>();
            private final SqliteStateStore store;

            RecordingSupervisor(SqliteStateStore store, JchaosConfig config) {
                super(null, null, null, null, config, null, clock);
                this.store = store;
            }

            @Override
            public synchronized LaunchResult launch(LaunchRequest request) {
                String jobId = request.input().jobId();
                boolean moved = store.write(
                        Durability.FULL,
                        writer -> writer.transitionJob(
                                jobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING).setStartedAt(clock.instant())));
                if (!moved) {
                    return LaunchResult.NOT_QUEUED;
                }
                launched.add(request);
                return LaunchResult.STARTED;
            }

            @Override
            public synchronized void tick() {}
        }

        private final LaunchPlanner planEverything = (job, candidate) -> Optional.of(LaunchRequest.agent(
                JobInput.of(job.jobId(), job.kind(), job.bugId(), job.attempt(), 1, 30, SHA),
                new WorktreeBase.BaseTip()));

        private SqliteStateStore store;
        private RecordingSupervisor supervisor;
        private Dispatcher dispatcher;

        @AfterEach
        void close() {
            if (store != null) {
                store.close();
            }
        }

        private void build(Mode mode, java.util.function.Function<JchaosConfig, LaunchPlanner> planner) throws IOException {
            Path home = tmp.resolve("dispatch-" + mode.wire());
            JchaosConfig config = config(home, mode);
            store = store(home);
            supervisor = new RecordingSupervisor(store, config);
            CommandConsumer consumer = new CommandConsumer(
                    store,
                    config,
                    clock,
                    new RecordingPodman().client(),
                    new DailyScheduler() {
                        @Override
                        public synchronized void scanNow() {}
                    },
                    new DiskGuard(store, null));
            dispatcher = new Dispatcher(store, config, clock, supervisor, consumer, planner.apply(config));
        }

        private JobState state(String jobId) {
            return store.job(jobId).orElseThrow().state();
        }

        @Test
        void inStageModeOnlyTriageJobsAreLaunchedAndTheOthersWaitInTheQueue() throws Exception {
            build(Mode.STAGE, config -> planEverything);
            Map<JobKind, String> queued = new EnumMap<>(JobKind.class);
            for (JobKind kind : JobKind.values()) {
                queued.put(kind, job(store, candidate(store, CandidateStatus.QUEUED, false), kind));
            }

            assertThat(dispatcher.dispatch()).containsExactly(queued.get(JobKind.TRIAGE));
            dispatcher.tick();

            assertThat(supervisor.launched).extracting(r -> r.input().jobId()).containsExactly(queued.get(JobKind.TRIAGE));
            for (JobKind kind : List.of(JobKind.AUTHOR, JobKind.REVIEW, JobKind.FIX, JobKind.RELEASE)) {
                assertThat(state(queued.get(kind))).as(kind.name()).isEqualTo(JobState.QUEUED);
            }
        }

        @Test
        void inProductionModeTheSameQueueLaunchesTheOtherKindsToo() throws Exception {
            build(Mode.PRODUCTION, config -> planEverything);
            String author = job(store, candidate(store, CandidateStatus.QUEUED, false), JobKind.AUTHOR);
            String fix = job(store, candidate(store, CandidateStatus.QUEUED, false), JobKind.FIX);
            String triage = job(store, candidate(store, CandidateStatus.QUEUED, false), JobKind.TRIAGE);

            assertThat(dispatcher.dispatch()).containsExactlyInAnyOrder(author, fix, triage);
        }

        @Test
        void theModeRuleAllowsTriageAndNothingElseInStageModeAndEverythingInProductionMode() {
            for (JobKind kind : JobKind.values()) {
                assertThat(DispatchRules.modeAllows(Mode.STAGE, kind)).as("stage " + kind).isEqualTo(kind == JobKind.TRIAGE);
                assertThat(DispatchRules.modeAllows(Mode.PRODUCTION, kind)).as("production " + kind).isTrue();
            }
        }

        @Test
        void aLongQueueOfOtherKindsIsNeverLaunchedInStageModeHoweverManyTicksPass() throws Exception {
            build(Mode.STAGE, config -> planEverything);
            for (int i = 0; i < 12; i++) {
                for (JobKind kind : List.of(JobKind.AUTHOR, JobKind.FIX, JobKind.REVIEW, JobKind.RELEASE)) {
                    job(store, candidate(store, CandidateStatus.QUEUED, i % 2 == 0), kind);
                }
            }

            for (int i = 0; i < 3; i++) {
                assertThat(dispatcher.dispatch()).isEmpty();
                dispatcher.tick();
            }

            assertThat(supervisor.launched).isEmpty();
            assertThat(store.jobsByState(EnumSet.of(JobState.QUEUED))).hasSize(48);
            assertThat(store.jobsByState(EnumSet.of(JobState.RUNNING, JobState.SUCCEEDED, JobState.FAILED))).isEmpty();
        }

        @Test
        void theDefaultPlannerKeepsAnAuthorJobQueuedInStageModeToo() throws Exception {
            build(Mode.STAGE, DefaultLaunchPlanner::new);
            String author = job(store, candidate(store, CandidateStatus.QUEUED, false), JobKind.AUTHOR);

            assertThat(dispatcher.dispatch()).isEmpty();
            assertThat(state(author)).isEqualTo(JobState.QUEUED);
        }
    }

    // ---- layer 3

    /**
     * The gateway refuses every code write in stage mode, called straight, with no watcher or dispatcher in front of
     * it: a {@link StageModeException}, a {@code stage_blocked} event and no request to GitHub, whatever the caller
     * would have done.
     */
    @Nested
    class GatewayLayer {

        private final OpContext ctx = OpContext.bug("JDK-9000001");
        private SqliteStateStore store;
        private FakeGitHub github;

        @BeforeEach
        void open() throws IOException {
            store = store(tmp.resolve("gateway"));
            github = new FakeGitHub();
        }

        @AfterEach
        void close() {
            store.close();
            github.close();
        }

        private DefaultGitHubGateway gateway(Mode mode) {
            return new DefaultGitHubGateway(
                    config(tmp.resolve("gateway"), mode),
                    new EnvSecrets(Map.of("GITHUB_API_KEY", KEY_GITHUB)),
                    store,
                    clock,
                    URI.create(github.baseUrl()),
                    HttpClient.newHttpClient(),
                    Duration.ofSeconds(10),
                    Duration.ZERO,
                    d -> {});
        }

        private Map<GatewayOperation, Consumer<GitHubGateway>> codeWrites() {
            Markers.Marker marker = new Markers.BackportMarker("JDK-9000001", SHA);
            Map<GatewayOperation, Consumer<GitHubGateway>> calls = new EnumMap<>(GatewayOperation.class);
            calls.put(GatewayOperation.PUSH_BRANCH, g -> g.pushBranch(ctx, "backport/JDK-9000001", SHA, false));
            calls.put(GatewayOperation.PUSH_TAG, g -> g.pushTag(ctx, "jdk-11.0.34-ga"));
            calls.put(GatewayOperation.DELETE_BRANCH, g -> g.deleteBranch(ctx, "backport/JDK-9000001"));
            calls.put(GatewayOperation.ENSURE_PULL, g -> g.ensurePull(ctx, marker, "backport/JDK-9000001", "title", "body"));
            calls.put(GatewayOperation.UPDATE_PULL, g -> g.updatePull(ctx, 10, Optional.of("title"), Optional.empty()));
            calls.put(GatewayOperation.CLOSE_PULL, g -> g.closePull(ctx, 10, "reason"));
            calls.put(GatewayOperation.SET_PULL_LABELS, g -> g.setPullLabels(ctx, 10, Set.of("review:approved")));
            calls.put(GatewayOperation.POST_REVIEW, g -> g.postReview(ctx, 10, SHA, ReviewEvent.COMMENT, "verdict"));
            calls.put(GatewayOperation.MERGE_PULL, g -> g.mergePull(ctx, 10, SHA, "title", "message"));
            calls.put(GatewayOperation.UPDATE_BRANCH, g -> g.updateBranch(ctx, 10, SHA));
            return calls;
        }

        @Test
        void theTableCoversEveryCodeOperationOfTheGateway() {
            Set<GatewayOperation> code = EnumSet.noneOf(GatewayOperation.class);
            for (GatewayOperation operation : GatewayOperation.values()) {
                if (operation.category() == GatewayOperation.Category.CODE) {
                    code.add(operation);
                }
            }

            assertThat(codeWrites().keySet()).isEqualTo(code).hasSize(10);
        }

        @Test
        void everyCodeWriteIsRefusedWithAStageBlockedEventAndNoRequest() {
            DefaultGitHubGateway gateway = gateway(Mode.STAGE);
            Map<GatewayOperation, Consumer<GitHubGateway>> calls = codeWrites();

            calls.forEach((operation, call) -> {
                int before = store.eventsByType(EventTypes.STAGE_BLOCKED, 0, 100).size();

                assertThatThrownBy(() -> call.accept(gateway))
                        .as(operation.name())
                        .isInstanceOfSatisfying(
                                StageModeException.class, e -> assertThat(e.operation()).isEqualTo(operation));

                List<Event> blocked = store.eventsByType(EventTypes.STAGE_BLOCKED, 0, 100);
                assertThat(blocked).as(operation.name()).hasSize(before + 1);
                Event last = blocked.getLast();
                assertThat(last.bugId()).contains("JDK-9000001");
                assertThat(last.detailJson().orElseThrow()).contains("\"operation\":\"" + operation.name() + "\"");
            });

            assertThat(store.eventsByType(EventTypes.STAGE_BLOCKED, 0, 100)).hasSize(calls.size());
            assertThat(github.requests()).as("a refused operation does not even reach the network").isEmpty();
        }

        @Test
        void inProductionModeTheSameCallsAreNotRefusedByTheStageRule() {
            DefaultGitHubGateway gateway = gateway(Mode.PRODUCTION);

            codeWrites().forEach((operation, call) -> {
                try {
                    call.accept(gateway);
                } catch (StageModeException e) {
                    org.assertj.core.api.Assertions.fail(operation.name() + " was refused by stage rule in PRODUCTION mode", e);
                } catch (Exception ignored) {
                    // Any other network/git error from fake endpoint is allowed
                }
            });

            assertThat(store.eventsByType(EventTypes.STAGE_BLOCKED, 0, 100)).isEmpty();
        }

        @Test
        void readsAndLedgerWritesStillWorkInStageModeAndAreNotBlocked() {
            DefaultGitHubGateway gateway = gateway(Mode.STAGE);

            int number = gateway
                    .ensureIssueByTitle(OpContext.none(), "[jchaos] Control", "body", Set.of())
                    .value()
                    .number();
            gateway.ensureComment(OpContext.none(), number, "daily:2026-12-02", "a comment");
            gateway.setIssueLabels(OpContext.none(), number, Set.of(Labels.BACKPORT, "status:staged"));
            gateway.ensureLabel(OpContext.none(), Labels.CPU_SECURITY);

            assertThat(gateway.issue(number)).isPresent();
            assertThat(gateway.findIssueByTitle("[jchaos] Control")).isPresent();
            assertThat(github.writes()).isNotEmpty();
            assertThat(store.eventsByType(EventTypes.STAGE_BLOCKED, 0, 100)).isEmpty();
        }
    }
}
