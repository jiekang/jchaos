package jchaos.e2e;

import static jchaos.fakes.GitFixture.git;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import jchaos.config.JchaosConfig;
import jchaos.config.Secrets;
import jchaos.fakes.GitFixture;
import jchaos.fakes.TestConfig;
import jchaos.git.DefaultProcessRunner;
import jchaos.git.GitCommand;
import jchaos.git.GitMirrorManager;
import jchaos.git.IntakeRepository;
import jchaos.git.MirrorLock;
import jchaos.git.WorktreeBase;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.podman.CliPodmanClient;
import jchaos.podman.ContainerState;
import jchaos.result.JobInput;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.NewJob;
import jchaos.store.SqliteStateStore;
import jchaos.store.SyncKeys;
import jchaos.supervisor.ContainerSupervisor;
import jchaos.supervisor.LaunchRequest;
import jchaos.supervisor.LaunchResult;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The end-to-end scenarios of the container supervisor: the real {@link ContainerSupervisor}, {@link CliPodmanClient},
 * {@link GitMirrorManager}, {@link IntakeRepository} and SQLite, with <b>rootless Podman</b> running the stub image
 * ({@code jchaos-agent:stub}, built from {@code docker/Dockerfile.stub} when it is missing). Local bare repositories
 * stand for {@code origin} and upstream. The stub picks its scenario from the bug id (see {@code docker/stub/bob}).
 *
 * <p>Run with {@code ./mvnw verify -Pe2e}. The tests fail, they are not skipped, when Podman or git does not work: a
 * green e2e run has to mean that containers ran.
 */
class PhaseTwoScenariosTest {

    private static final String IMAGE_TAG = "stub";
    private static final Path MARKERS = Paths.get("/tmp/jchaos-e2e-hostile");
    private static final Duration PATIENCE = Duration.ofSeconds(150);
    private static final String BOB_KEY = "e2e-bob-key-not-a-secret-1234";
    private static final String GITHUB_KEY = "e2e-github-key-not-a-secret-5678";

    private static String network;

    @TempDir
    Path tmp;

    Path home;
    Path origin;
    String originSha;
    String upstreamSha;
    JchaosConfig config;
    SqliteStateStore store;
    GitMirrorManager mirror;
    IntakeRepository intake;
    CliPodmanClient podman;
    ContainerSupervisor supervisor;
    int seq;

    @BeforeAll
    static void podmanAndImage() throws Exception {
        GitFixture.assumeGit();
        assertThat(shell(Path.of("."), "podman", "info", "--format", "{{.Host.Security.Rootless}}").strip())
                .as("the e2e tests need rootless podman")
                .isEqualTo("true");
        if (shellStatus(Path.of("."), "podman", "image", "exists", "jchaos-agent:" + IMAGE_TAG) != 0) {
            Path context = Path.of("..").toAbsolutePath().normalize();
            shell(context, "podman", "build", "-q", "-f", "docker/Dockerfile.stub", "-t", "jchaos-agent:" + IMAGE_TAG, ".");
        }
        network = "jchaos-e2e-" + ProcessHandle.current().pid();
        shell(Path.of("."), "podman", "network", "create", "--internal", network);
    }

    @AfterAll
    static void removeNetwork() throws Exception {
        if (network != null) {
            shellStatus(Path.of("."), "podman", "network", "rm", "--force", network);
        }
    }

    @BeforeEach
    void setUp() throws IOException {
        home = tmp.resolve("home");
        Files.createDirectories(home);
        origin = remote("origin-src", "origin.git", "class Main {}\n");
        Path upstream = remote("upstream-src", "upstream.git", "class Up {}\n");
        originSha = git(origin, "rev-parse", "refs/heads/master").strip();
        upstreamSha = git(upstream, "rev-parse", "refs/heads/master").strip();
        deleteTree(MARKERS);
        start(Map.of());
    }

    private void start(Map<String, String> overrides) {
        if (store != null) {
            store.close();
        }
        Map<String, String> props = new java.util.HashMap<>(Map.of(
                "jchaos.image.tag", IMAGE_TAG,
                "jchaos.network.name", network,
                "jchaos.limits.memory-gb", "1",
                "jchaos.timeout.author", "90s",
                "jchaos.timeout.triage", "90s"));
        props.putAll(overrides);
        config = TestConfig.of(home, props);
        Clock clock = Clock.systemUTC();
        store = SqliteStateStore.open(home.resolve("state.db"), clock);
        DefaultProcessRunner runner = new DefaultProcessRunner(clock);
        MirrorLock lock = new MirrorLock();
        mirror = new GitMirrorManager(
                home,
                "master",
                new GitMirrorManager.Remote(origin.toString(), GitCommand.Protocol.FILE),
                new GitMirrorManager.Remote(tmp.resolve("upstream.git").toString(), GitCommand.Protocol.FILE),
                Optional::empty,
                runner,
                lock,
                clock);
        mirror.ensureMirror();
        mirror.fetchUpstream();
        intake = new IntakeRepository(runner, home, lock);
        Secrets secrets = new Secrets() {
            @Override
            public String githubApiKey() {
                return GITHUB_KEY;
            }

            @Override
            public String bobApiKey() {
                return BOB_KEY;
            }
        };
        podman = new CliPodmanClient(runner, secrets);
        supervisor = new ContainerSupervisor(store, mirror, podman, intake, config, secrets, clock);
    }

    @AfterEach
    void cleanUp() throws Exception {
        if (store != null) {
            store.close();
        }
        for (ContainerState container : podman.listJobContainers()) {
            podman.remove(container.name());
        }
        deleteTree(MARKERS);
    }

    // ---- scenarios

    @Test
    void successCommitsReachTheMirrorAndTheJobSucceeds() {
        String id = runToEnd("JDK-9000001", JobKind.AUTHOR);

        Job job = job(id);
        assertThat(job.state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(job.exitCode()).hasValue(0);
        assertThat(job.resultJson()).get().asString().contains("READY");
        assertThat(mirror.resolve(IntakeRepository.mirrorRef(id))).isPresent();
        assertThat(mirror.subject(mirror.resolve(IntakeRepository.mirrorRef(id)).orElseThrow())).contains("9000001: stub backport");
        assertThat(home.resolve("worktrees").resolve(id)).doesNotExist();
        assertThat(home.resolve("jobs").resolve(id).resolve("bob.jsonl")).exists();
        assertThat(home.resolve("jobs").resolve(id).resolve("inspect.json")).exists();
        assertThat(podman.listJobContainers()).isEmpty();
        assertThat(types(id)).containsSubsequence(EventTypes.JOB_STARTED, EventTypes.JOB_SUCCEEDED, EventTypes.RESULT_ACCEPTED);
    }

    @Test
    void aTriageJobSucceedsWithoutABundle() {
        String id = runToEnd("JDK-9000001", JobKind.TRIAGE);

        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(job(id).resultJson()).get().asString().contains("ACCEPT");
    }

    @Test
    void theApiKeyReachesTheContainerButNeverTheDaemonsFiles() throws IOException {
        String id = runToEnd("JDK-9000001", JobKind.AUTHOR);

        try (Stream<Path> files = Files.walk(home.resolve("jobs").resolve(id))) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                assertThat(Files.readString(file, StandardCharsets.ISO_8859_1)).doesNotContain(BOB_KEY).doesNotContain(GITHUB_KEY);
            }
        }
        for (Event event : store.eventsOf("JDK-9000001", 100)) {
            assertThat(event.detailJson().orElse("")).doesNotContain(BOB_KEY);
        }
    }

    @Test
    void theTurnAndCostLimitsAreLimitReachedAndConsumeAnAttempt() {
        for (String bug : List.of("JDK-9000002", "JDK-9000011")) {
            String id = runToEnd(bug, JobKind.AUTHOR);

            Job job = job(id);
            assertThat(job.state()).as(bug).isEqualTo(JobState.QUEUED);
            assertThat(job.attempt()).as(bug).isEqualTo(2);
            assertThat(job.failureReason()).as(bug).contains("LIMIT_REACHED");
            assertThat(job.notBefore()).as(bug).isPresent();
            assertThat(home.resolve("worktrees").resolve(id)).as(bug).doesNotExist();
        }
    }

    @Test
    void bobOutagesConsumeNoAttemptAndPauseTheDispatcher() {
        for (String bug : List.of("JDK-9000003", "JDK-9000010")) {
            String id = runToEnd(bug, JobKind.AUTHOR);

            Job job = job(id);
            assertThat(job.state()).as(bug).isEqualTo(JobState.QUEUED);
            assertThat(job.attempt()).as(bug).isEqualTo(1);
            assertThat(job.failureReason()).as(bug).contains("BOB_UNAVAILABLE");
            assertThat(job.notBefore()).as(bug).isEmpty();
            assertThat(store.syncState(SyncKeys.DISPATCH_PAUSED_UNTIL)).as(bug).isPresent();
            assertThat(types(id)).as(bug).contains(EventTypes.BOB_UNAVAILABLE);
        }
        assertThat(config.bob().outagePause()).isEqualTo(Duration.ofMinutes(15));
    }

    @Test
    void aContainerThatIsOutOfMemoryIsOomKilled() {
        String id = runToEnd("JDK-9000004", JobKind.AUTHOR);

        assertThat(job(id).failureReason()).contains("OOM_KILLED");
        assertThat(job(id).attempt()).isEqualTo(2);
    }

    @Test
    void aContainerPastItsTimeoutIsKilled() {
        start(Map.of("jchaos.timeout.author", "6s"));

        String id = runToEnd("JDK-9000005", JobKind.AUTHOR);

        assertThat(job(id).failureReason()).contains("TIMEOUT");
        assertThat(job(id).attempt()).isEqualTo(2);
        assertThat(podman.listJobContainers()).isEmpty();
    }

    @Test
    void anInvalidMissingOrCrashedResultFailsTheAttempt() {
        Map<String, String> expected = Map.of(
                "JDK-9000006", "INVALID_RESULT", "JDK-9000008", "INVALID_RESULT", "JDK-9000009", "NON_ZERO_EXIT_3");
        expected.forEach((bug, reason) -> {
            String id = runToEnd(bug, JobKind.AUTHOR);

            assertThat(job(id).failureReason()).as(bug).contains(reason);
            assertThat(job(id).attempt()).as(bug).isEqualTo(2);
        });
    }

    @Test
    void aFailedJobKeepsItsWorkspaceForTheRetentionWindowAndIsThenSwept() throws Exception {
        start(Map.of("jchaos.limits.max-attempts", "1", "jchaos.retention.failed-worktree", "3s"));

        String id = runToEnd("JDK-9000009", JobKind.AUTHOR);

        assertThat(job(id).state()).isEqualTo(JobState.FAILED);
        assertThat(home.resolve("worktrees").resolve(id)).exists();
        assertThat(home.resolve("jobs").resolve(id).resolve("agent.log")).content().contains("stub bob: crashed");

        Thread.sleep(3500);
        supervisor.tick();

        assertThat(home.resolve("worktrees").resolve(id)).doesNotExist();
        assertThat(home.resolve("jobs").resolve(id)).doesNotExist();
        assertThat(job(id).state()).isEqualTo(JobState.FAILED);
    }

    // ---- the hostile worktree (architecture 9.1)

    @Test
    void aHostileWorktreeIsHarvestedWithoutRunningAnythingOfIt() throws Exception {
        String id = start("JDK-9000007", JobKind.AUTHOR);
        awaitExit(id);
        Path workspace = home.resolve("worktrees").resolve(id);
        makePlantedPathsPointAtTheHost(id, workspace);
        assertThatThePlantIsLive(workspace);

        awaitReaped(id);

        assertThat(MARKERS).as("nothing planted by the agent was executed on the host").doesNotExist();
        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(mirror.resolve(IntakeRepository.mirrorRef(id))).isPresent();
    }

    @Test
    void aCommondirRedirectionIsNeverFollowed() throws Exception {
        String id = start("JDK-9000012", JobKind.AUTHOR);
        awaitExit(id);
        Path workspace = home.resolve("worktrees").resolve(id);
        makePlantedPathsPointAtTheHost(id, workspace);

        awaitReaped(id);

        assertThat(MARKERS).as("nothing planted by the agent was executed on the host").doesNotExist();
        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(job(id).resultJson()).get().asString().contains("CANNOT_BACKPORT");
        assertThat(home.resolve("worktrees").resolve(id)).doesNotExist();
    }

    /**
     * The stub plants paths of the container ({@code /workspace/jdk/.git/evil.sh}). The test rewrites them to the host
     * paths, so that the plant is live for anything on the host that runs git in the workspace. The daemon must not.
     */
    private void makePlantedPathsPointAtTheHost(String id, Path workspace) throws IOException {
        Path jobDir = home.resolve("jobs").resolve(id);
        try (Stream<Path> files = Files.walk(workspace.resolve(".git"))) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                byte[] bytes = Files.readAllBytes(file);
                String text = new String(bytes, StandardCharsets.ISO_8859_1);
                if (text.contains("/workspace/jdk/.git") || text.contains("/workspace/job/")) {
                    Files.writeString(
                            file,
                            text.replace("/workspace/jdk/.git", workspace.resolve(".git").toString())
                                    .replace("/workspace/job/", jobDir + "/"),
                            StandardCharsets.ISO_8859_1);
                }
            }
        }
    }

    /** Control: plain git on the host does run what the stub planted. This is what the daemon is protected from. */
    private void assertThatThePlantIsLive(Path workspace) throws Exception {
        shellStatus(workspace, "git", "status", "--porcelain");
        assertThat(MARKERS).as("the planted fsmonitor is live: plain git runs it").exists();
        deleteTree(MARKERS);
    }

    // ---- harness

    private String start(String bug, JobKind kind) throws IOException {
        String id = "01HZ0000000000000000000" + String.format("%03d", ++seq);
        store.run(Durability.NORMAL, w -> w.insertJob(new NewJob(id, bug, kind, "fp-" + id)));
        JobInput input = JobInput.of(id, kind, bug, 1, 2, 90, upstreamSha);
        if (kind == JobKind.AUTHOR) {
            input = input.withBranch("backport/" + bug, originSha);
        }
        assertThat(supervisor.launch(LaunchRequest.agent(input, new WorktreeBase.BaseTip())))
                .as("launch of " + bug)
                .isEqualTo(LaunchResult.STARTED);
        return id;
    }

    /** Launches, then ticks like the supervisor loop until the job leaves {@code RUNNING}. */
    private String runToEnd(String bug, JobKind kind) {
        try {
            String id = start(bug, kind);
            awaitReaped(id);
            return id;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private void awaitReaped(String id) {
        long deadline = System.nanoTime() + PATIENCE.toNanos();
        while (job(id).state() == JobState.RUNNING) {
            assertThat(System.nanoTime()).as("job " + id + " is still running").isLessThan(deadline);
            supervisor.tick();
            if (job(id).state() == JobState.RUNNING) {
                sleep(500);
            }
        }
    }

    private void awaitExit(String id) {
        long deadline = System.nanoTime() + PATIENCE.toNanos();
        while (podman.inspect(ContainerSupervisor.containerName(id)).map(ContainerState::running).orElse(false)) {
            assertThat(System.nanoTime()).as("container of " + id + " is still running").isLessThan(deadline);
            sleep(250);
        }
    }

    private Job job(String id) {
        return store.job(id).orElseThrow();
    }

    private List<String> types(String id) {
        return store.eventsOf(job(id).bugId(), 200).stream()
                .filter(e -> e.jobId().filter(id::equals).isPresent())
                .map(Event::type)
                .toList()
                .reversed();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private Path remote(String work, String bare, String source) throws IOException {
        Path w = Files.createDirectories(tmp.resolve(work));
        git(w, "init", "--quiet", "--initial-branch=master");
        GitFixture.write(w, "src/Main.java", source);
        git(w, "add", "-A");
        git(w, "commit", "--quiet", "-m", "8300001: first");
        Path b = tmp.resolve(bare);
        git(tmp, "clone", "--quiet", "--bare", w.toString(), b.toString());
        return b;
    }

    private static void deleteTree(Path path) throws IOException {
        if (Files.exists(path)) {
            try (Stream<Path> walk = Files.walk(path)) {
                for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.delete(p);
                }
            }
        }
    }

    private static String shell(Path dir, String... command) throws Exception {
        Process process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(10, TimeUnit.MINUTES)).isTrue();
        assertThat(process.exitValue()).as(String.join(" ", command) + "\n" + output).isZero();
        return output;
    }

    private static int shellStatus(Path dir, String... command) throws Exception {
        Process process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        assertThat(process.waitFor(10, TimeUnit.MINUTES)).isTrue();
        return process.exitValue();
    }
}
