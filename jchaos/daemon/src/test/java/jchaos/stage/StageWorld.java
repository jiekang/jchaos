package jchaos.stage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import jchaos.config.EnvSecrets;
import jchaos.config.JchaosConfig;
import jchaos.dispatch.Dispatcher;
import jchaos.dispatch.ProductionLaunchPlanner;
import jchaos.fakes.GitFixture;
import jchaos.fakes.TestConfig;
import jchaos.git.DefaultProcessRunner;
import jchaos.git.GitCommand;
import jchaos.git.GitMirrorManager;
import jchaos.git.IntakeRepository;
import jchaos.git.MirrorLock;
import jchaos.github.DefaultGitHubGateway;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.ops.CommandConsumer;
import jchaos.ops.DailyReportGenerator;
import jchaos.ops.DiskGuard;
import jchaos.podman.PodmanClient;
import jchaos.publish.LabelMirror;
import jchaos.publish.Publisher;
import jchaos.publish.PublicationLoop;
import jchaos.scan.DailyScheduler;
import jchaos.scan.TestSchedulers;
import jchaos.store.Candidate;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.SqliteStateStore;
import jchaos.supervisor.ContainerSupervisor;
import jchaos.watch.LedgerWatcher;

/**
 * The stage-mode daemon wired by hand, with real components everywhere except at the two outer edges: GitHub is a
 * {@link FakeGitHub} (WireMock) and the containers come from the {@link PodmanFactory} (a scripted client for the
 * in-process test, rootless Podman with the stub image for the end-to-end test). Upstream and {@code origin} are local
 * bare repositories built by {@link #upstreamFixture}.
 *
 * <p>Publication is the daemon's own: the {@link PublicationLoop} (WP3.7) is built the way the CDI container builds it
 * and driven by {@link #bootstrap} and {@link #publish}, exactly the two calls the daemon makes ({@code DaemonLifecycle}
 * and the scheduled tick). Nothing in this world calls {@code Publisher} or {@code DailyReportGenerator} itself, so what
 * reaches GitHub is what the daemon would publish. The loop runs on a clock that {@link #nextUtcDay} moves forward, so
 * the daily report of the day just lived through is due.
 */
public final class StageWorld implements AutoCloseable {

    /** The stub {@code bob} answers ACCEPT with {@code security: false} for this bug (and for any other not listed). */
    public static final String ACCEPTED_BUG = "JDK-9000001";

    /** The stub answers EXCLUDE for this bug. */
    public static final String EXCLUDED_BUG = "JDK-9000013";

    /** The stub answers ACCEPT with {@code security: true} for this bug. */
    public static final String SECURITY_BUG = "JDK-9000014";

    /** The bugs of the fixture upstream, in commit order. */
    public static final List<String> BUGS = List.of(ACCEPTED_BUG, EXCLUDED_BUG, SECURITY_BUG);

    private static final String SCAN_SINCE = "2026-11-15";
    private static final String KEY_GITHUB = "ghp_stage-test-key-not-a-secret";
    private static final String KEY_BOB = "bob-stage-test-key-not-a-secret";

    /** Builds the Podman client from the process runner and the secrets of the world. */
    @FunctionalInterface
    public interface PodmanFactory {
        PodmanClient create(DefaultProcessRunner runner, jchaos.config.Secrets secrets);
    }

    public final Path root;
    public final Path home;
    public final Path upstreamSource;
    public final Path upstream;
    public final Path origin;
    public final Clock clock;
    public final JchaosConfig config;
    public final SqliteStateStore store;
    public final FakeGitHub github;
    public final DefaultGitHubGateway gateway;
    public final GitMirrorManager mirror;
    public final PodmanClient podman;
    public final ContainerSupervisor supervisor;
    public final DailyScheduler scheduler;
    public final LedgerWatcher watcher;
    public final Dispatcher dispatcher;
    public final PublicationLoop publication;
    private final Duration pollInterval;
    private final ShiftedClock publicationClock;

    private StageWorld(Path root, Clock clock, Map<String, String> overrides, Duration pollInterval, PodmanFactory podmanFactory)
            throws IOException {
        this.root = root;
        this.clock = clock;
        this.pollInterval = pollInterval;
        home = Files.createDirectories(root.resolve("home"));
        upstreamSource = root.resolve("upstream-src");
        upstream = root.resolve("upstream.git");
        origin = root.resolve("origin.git");
        upstreamFixture();
        originFixture();

        github = new FakeGitHub();
        Map<String, String> props = new HashMap<>(Map.of(
                "jchaos.mode", "stage",
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.scan.since", SCAN_SINCE));
        props.putAll(overrides);
        config = TestConfig.of(home, props);
        store = SqliteStateStore.open(home.resolve("state.db"), clock);

        DefaultProcessRunner runner = new DefaultProcessRunner(clock);
        MirrorLock lock = new MirrorLock();
        mirror = new GitMirrorManager(
                home,
                "master",
                new GitMirrorManager.Remote(origin.toString(), GitCommand.Protocol.FILE),
                new GitMirrorManager.Remote(upstream.toString(), GitCommand.Protocol.FILE),
                Optional::empty,
                runner,
                lock,
                clock);
        mirror.ensureMirror();
        mirror.fetchOrigin();
        mirror.fetchUpstream();

        EnvSecrets secrets = new EnvSecrets(Map.of("GITHUB_API_KEY", KEY_GITHUB, "BOB_API_KEY", KEY_BOB));
        podman = podmanFactory.create(runner, secrets);
        supervisor = new ContainerSupervisor(
                store, mirror, podman, new IntakeRepository(runner, home, lock), config, secrets, clock);
        gateway = gateway(config);
        scheduler = TestSchedulers.create(config, store, mirror, clock);
        watcher = new LedgerWatcher(store, gateway, config, clock);
        dispatcher = new Dispatcher(
                store,
                config,
                clock,
                supervisor,
                new CommandConsumer(store, config, clock, podman, scheduler, new DiskGuard(store, mirror), null),
                new ProductionLaunchPlanner(config, store, gateway, mirror, null, null));
        publicationClock = new ShiftedClock(clock);
        LabelMirror labelMirror = new LabelMirror(gateway);
        publication = new PublicationLoop(
                new Publisher(gateway, store, labelMirror),
                gateway,
                store,
                labelMirror,
                new DailyReportGenerator(store, gateway, config, clock),
                config,
                publicationClock);
    }

    public static StageWorld create(
            Path root, Clock clock, Map<String, String> overrides, Duration pollInterval, PodmanFactory podmanFactory) {
        try {
            return new StageWorld(root, clock, overrides, pollInterval, podmanFactory);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A gateway of this world's GitHub, with {@code mode} taken from {@code gatewayConfig} (no pacing). */
    public DefaultGitHubGateway gateway(JchaosConfig gatewayConfig) {
        return new DefaultGitHubGateway(
                gatewayConfig,
                new EnvSecrets(Map.of("GITHUB_API_KEY", KEY_GITHUB, "BOB_API_KEY", KEY_BOB)),
                store,
                clock,
                java.net.URI.create(github.baseUrl()),
                java.net.http.HttpClient.newHttpClient(),
                Duration.ofSeconds(10),
                Duration.ZERO,
                d -> {});
    }

    /** The configuration of this world with other values, for a component that must disagree with the rest. */
    public JchaosConfig configWith(Map<String, String> overrides) {
        Map<String, String> props = new HashMap<>(Map.of(
                "jchaos.mode", "stage",
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.scan.since", SCAN_SINCE));
        props.putAll(overrides);
        return TestConfig.of(home, props);
    }

    @Override
    public void close() {
        store.close();
        github.close();
    }

    // ---- fixtures

    /**
     * The fixture upstream: a base commit before {@code scan.since} and four first-parent commits after it, one of
     * which has no bug id (and so is skipped by the scan).
     */
    private void upstreamFixture() throws IOException {
        Files.createDirectories(upstreamSource);
        GitFixture.git(upstreamSource, "init", "--quiet", "--initial-branch=master");
        GitFixture.write(upstreamSource, "src/Main.java", "class Main {}\n");
        GitFixture.write(upstreamSource, "make/autoconf/version-numbers", "DEFAULT_VERSION_UPDATE=33\n");
        GitFixture.git(upstreamSource, "add", "-A");
        commitUpstream("8300001: first", "2026-11-01T12:00:00Z");
        GitFixture.git(root, "clone", "--quiet", "--bare", upstreamSource.toString(), upstream.toString());
        pushUpstream("9000001: Accepted change", "2026-12-01T10:00:00Z");
        pushUpstream("9000013: Excluded cleanup", "2026-12-01T11:00:00Z");
        pushUpstream("Housekeeping without a bug id", "2026-12-01T11:30:00Z");
        pushUpstream("9000014: Security hardening", "2026-12-01T12:00:00Z");
    }

    private void originFixture() throws IOException {
        Path source = Files.createDirectories(root.resolve("origin-src"));
        GitFixture.git(source, "init", "--quiet", "--initial-branch=master");
        GitFixture.write(source, "src/Main.java", "class Main {}\n");
        GitFixture.git(source, "add", "-A");
        GitFixture.run(source, Map.of(), "commit", "--quiet", "-m", "8300001: first");
        GitFixture.git(root, "clone", "--quiet", "--bare", source.toString(), origin.toString());
    }

    private String commitUpstream(String message, String isoDate) {
        Map<String, String> env = Map.of("GIT_AUTHOR_DATE", isoDate, "GIT_COMMITTER_DATE", isoDate);
        GitFixture.run(upstreamSource, env, "commit", "--allow-empty", "--quiet", "-m", message);
        return GitFixture.git(upstreamSource, "rev-parse", "HEAD").strip();
    }

    /** Adds a commit to upstream, as a new day of OpenJDK work would. Returns its sha. */
    public String pushUpstream(String message, String isoDate) {
        String sha = commitUpstream(message, isoDate);
        GitFixture.git(upstreamSource, "push", "--quiet", upstream.toString(), "master");
        return sha;
    }

    // ---- the stage cycle, one step at a time

    /** The startup bootstrap of the daemon: the repository labels and the control issue. */
    public void bootstrap() {
        publication.bootstrap();
    }

    public void scan() {
        scheduler.scanNow();
    }

    public void watch() {
        watcher.tick();
    }

    /** One tick of the publication loop: everything that changed in SQLite since the last one goes to GitHub. */
    public void publish() {
        publication.tick();
    }

    /**
     * Moves the publication loop's clock to the same time one UTC day later, so the next {@link #publish} finds the
     * day just lived through over and posts its report. The rest of the world keeps its own clock.
     */
    public void nextUtcDay() {
        publicationClock.shift = publicationClock.shift.plus(Duration.ofDays(1));
    }

    /** Ticks the dispatcher until no job is queued or running, or fails after {@code patience}. */
    public void runJobsToEnd(Duration patience) {
        long deadline = System.nanoTime() + patience.toNanos();
        while (true) {
            dispatcher.tick();
            if (jobs(JobState.QUEUED, JobState.RUNNING).isEmpty()) {
                return;
            }
            if (System.nanoTime() > deadline) {
                throw new AssertionError("jobs are still queued or running: " + jobs(JobState.QUEUED, JobState.RUNNING));
            }
            sleep(pollInterval);
        }
    }

    /**
     * One normal stage day: startup, a scan, publication, every triage job to its end, the watcher, publication of the
     * verdicts, a second watcher cycle over the published labels, and midnight, which brings the daily report.
     */
    public void runOneStageDay(Duration patience) {
        bootstrap();
        publish();
        scan();
        publish();
        runJobsToEnd(patience);
        watch();
        publish();
        watch();
        publish();
        nextUtcDay();
        publish();
    }

    // ---- what the tests read

    public List<Candidate> candidates() {
        return store.candidatesByStatus(EnumSet.allOf(CandidateStatus.class));
    }

    public Candidate candidate(String bugId) {
        return store.candidate(bugId).orElseThrow();
    }

    public List<Job> jobs(JobState... states) {
        return store.jobsByState(EnumSet.of(states[0], states));
    }

    public List<Job> jobsOf(String bugId) {
        return store.jobsOf(bugId);
    }

    public List<Job> allJobs() {
        return store.jobsByState(EnumSet.allOf(JobState.class));
    }

    public List<Job> jobsOfKind(JobKind kind) {
        return allJobs().stream().filter(j -> j.kind() == kind).toList();
    }

    public List<Event> events(String type) {
        return store.eventsByType(type, 0, 10_000);
    }

    public List<Event> stageBlocked() {
        return events(EventTypes.STAGE_BLOCKED);
    }

    private static void sleep(Duration duration) {
        if (duration.isZero()) {
            return;
        }
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** The world's clock plus a whole number of days, for the publication loop only. */
    private static final class ShiftedClock extends Clock {
        private final Clock base;
        Duration shift = Duration.ZERO;

        ShiftedClock(Clock base) {
            this.base = base;
        }

        @Override
        public ZoneId getZone() {
            return base.getZone();
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return base.instant().plus(shift);
        }
    }
}
