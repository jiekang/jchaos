package jchaos.e2e.prod;

import static jchaos.fakes.GitFixture.git;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import jchaos.config.JchaosConfig;
import jchaos.config.Secrets;
import jchaos.fakes.GitFixture;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.fakes.TestConfig;
import jchaos.gate.MergeGate;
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
import jchaos.store.CiAssessJob;
import jchaos.store.CiRun;
import jchaos.store.Durability;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.NewCandidate;
import jchaos.store.SqliteStateStore;
import jchaos.supervisor.ContainerSupervisor;
import jchaos.supervisor.LaunchRequest;
import jchaos.supervisor.LaunchResult;
import jchaos.watch.CiEvidence;
import jchaos.watch.CiEvidenceStore;
import jchaos.watch.CiFailureLog;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The CI assessment against a real container: the real {@link ContainerSupervisor}, {@link CliPodmanClient}, mirror and SQLite,
 * rootless Podman running the stub image ({@code jchaos-agent:stub}), whose {@code bob} picks its {@code ci-assess}
 * scenario from the bug id ({@code docker/stub/bob}). The scenarios that need the whole watch cycle (merge,
 * fix path, crash and restart) run against the same stub in {@code jchaos.prod.CiAssessPipelineTest} with the fake
 * Podman, where they also run in {@code verify}; here the part that only a container can show is checked: what
 * the container receives and cannot reach (criterion 8), and that the result of every stub scenario passes the
 * daemon's reap and then the waiver conditions W1 to W5 as it must (criteria 3 and 4).
 *
 * <p>Run with {@code ./mvnw verify -Pe2e}. The tests fail, they are not skipped, when Podman does not work.
 */
class CiAssessE2eTest {

    private static final String IMAGE_TAG = "stub";
    private static final Duration PATIENCE = Duration.ofSeconds(150);
    private static final String BOB_KEY = "e2e-bob-key-not-a-secret-1234";
    private static final String GITHUB_KEY = "e2e-github-key-not-a-secret-5678";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int PR = 12;
    private static final long RUN = 987654321L;
    private static final String LINUX = "test-linux-x64";
    private static final String WINDOWS = "test-windows-x64";
    private static final String LINE_LINUX = "java.net.SocketTimeoutException: Read timed out";
    private static final String LINE_WINDOWS = "The runner has received a shutdown signal.";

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
    CiEvidenceStore evidence;
    CliPodmanClient podman;
    ContainerSupervisor supervisor;
    MergeGate mergeGate;
    int seq;
    int lastPr;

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
        network = "jchaos-e2e-ca-" + ProcessHandle.current().pid();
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
        home = Files.createDirectories(tmp.resolve("home"));
        origin = remote("origin-src", "origin.git", "class Main {}\n");
        Path upstream = remote("upstream-src", "upstream.git", "class Up {}\n");
        originSha = git(origin, "rev-parse", "refs/heads/master").strip();
        upstreamSha = git(upstream, "rev-parse", "refs/heads/master").strip();
        config = TestConfig.of(home, new HashMap<>(Map.of(
                "jchaos.image.tag", IMAGE_TAG,
                "jchaos.network.name", network,
                "jchaos.limits.memory-gb", "1",
                "jchaos.timeout.ci-assess", "90s")));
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
        IntakeRepository intake = new IntakeRepository(runner, home, lock);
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
        evidence = new CiEvidenceStore(config);
        mergeGate = new MergeGate(store, mirror, config, evidence, new RecordingGitHubGateway());
    }

    @AfterEach
    void cleanUp() throws Exception {
        if (store != null) {
            store.close();
        }
        for (ContainerState container : podman.listJobContainers()) {
            podman.remove(container.name());
        }
    }

    // ---- scenarios (acceptance criteria 3 and 4: what the daemon makes of each stub result)

    @Test
    void c3a_unrelatedHighPassesTheReapAndW1ToW4AndStopsOnlyAtW5BecauseThereIsNoPrInThisHarness() throws Exception {
        String id = assess("JDK-9000015");

        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(assessedOutcome(id)).isEqualTo("UNRELATED");
        assertThat(mergeGate.evaluateWaiver(job(id)).failingCondition()).hasValue("W5");
    }

    @Test
    void c3b_relatedIsRecordedAndRefusedAtW2() throws Exception {
        String id = assess("JDK-9000016");

        assertThat(assessedOutcome(id)).isEqualTo("RELATED");
        assertThat(mergeGate.evaluateWaiver(job(id)).failingCondition()).hasValue("W2");
    }

    @Test
    void c3c_inconclusiveAndMediumConfidenceAreRefusedAtW2() throws Exception {
        String inconclusive = assess("JDK-9000017");
        String medium = assess("JDK-9000020");

        assertThat(assessedOutcome(inconclusive)).isEqualTo("INCONCLUSIVE");
        assertThat(mergeGate.evaluateWaiver(job(inconclusive)).failingCondition()).hasValue("W2");
        assertThat(assessedOutcome(medium)).isEqualTo("UNRELATED");
        assertThat(mergeGate.evaluateWaiver(job(medium)).failingCondition()).hasValue("W2");
    }

    @Test
    void c3d_evidenceThatIsInNoLogIsAValidResultTheDaemonRefusesAtW3() throws Exception {
        String id = assess("JDK-9000018");

        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        JsonNode result = JSON.readTree(job(id).resultJson().orElseThrow());
        String privateLog = evidence.privateFailureLog(lastPr, originSha, RUN).orElseThrow();
        for (JsonNode failure : result.path("failures")) {
            assertThat(privateLog).doesNotContain(failure.path("evidence").asText());
        }
        assertThat(mergeGate.evaluateWaiver(job(id)).failingCondition()).hasValue("W3");
    }

    @Test
    void c4_aMalformedResultIsRejectedAndTheJobIsRetriedWithoutAnAssessmentOrAWaiver() throws Exception {
        String id = start("JDK-9000019");
        awaitLeftRunning(id);

        assertThat(job(id).state()).isNotEqualTo(JobState.SUCCEEDED);
        assertThat(store.eventsOf("JDK-9000019", 100)).extracting(e -> e.type())
                .doesNotContain(EventTypes.CI_ASSESSED, EventTypes.CI_WAIVER_GRANTED);
        assertThat(mergeGate.evaluateWaiver(job(id)).granted()).isFalse();
    }

    // ---- criterion 8: what the container gets and cannot reach

    @Test
    void c8_theContainerHasNoGitHubCredentialNoCcacheNoBuildJobsAndNoBundleIsHarvested() throws Exception {
        String id = assess("JDK-9000015");

        Path jobDir = home.resolve("jobs").resolve(id);
        String inspect = Files.readString(jobDir.resolve("inspect.json"));
        assertThat(inspect).doesNotContain(GITHUB_KEY).doesNotContain("GITHUB_API_KEY").doesNotContain("ccache");
        assertThat(inspect).contains(network);
        JsonNode jobJson = JSON.readTree(Files.readString(jobDir.resolve("job.json")));
        assertThat(jobJson.has("build_jobs")).isFalse();
        assertThat(jobDir.resolve("result.bundle")).doesNotExist();
        assertThat(mirror.resolve(IntakeRepository.mirrorRef(id))).as("nothing was harvested").isEmpty();
        assertThat(home.resolve("worktrees").resolve(id)).doesNotExist();
        assertThat(podman.listJobContainers()).isEmpty();
        // the private evidence directory of the daemon is not part of any mount
        assertThat(inspect).doesNotContain("ci-evidence");
        try (var files = Files.walk(home.resolve("jobs"))) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                assertThat(Files.readString(file, StandardCharsets.ISO_8859_1)).as(file.toString()).doesNotContain(GITHUB_KEY);
            }
        }
    }

    // ---- harness

    /** Launches the {@code ci-assess} job of a stub scenario and ticks until it left {@code RUNNING}. */
    private String assess(String bug) throws Exception {
        String id = start(bug);
        awaitLeftRunning(id);
        assertThat(job(id).state())
                .as("the job of " + bug + ": " + store.eventsOf(bug, 20).stream()
                        .filter(e -> e.type().startsWith("result_") || e.type().startsWith("job_"))
                        .map(e -> e.type() + e.detailJson().orElse(""))
                        .toList())
                .isEqualTo(JobState.SUCCEEDED);
        return id;
    }

    private String start(String bug) throws Exception {
        String id = "01HZ0000000000000000000" + String.format("%03d", ++seq);
        int pr = PR + seq;
        lastPr = pr;
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bug, "stub " + bug, upstreamSha));
            w.updateCandidate(bug, Optional.empty(), jchaos.store.CandidatePatch.create().setPrNumber(pr));
            w.insertJob(CiAssessJob.newJob(id, bug, new CiAssessJob.Target(pr, originSha, RUN)));
            w.upsertCiRun(new CiRun(pr, originSha, OptionalLong.of(RUN), Optional.empty(), Optional.of("completed"),
                    Optional.of("failure"), Optional.of("[\"" + LINUX + "\",\"" + WINDOWS + "\"]"), java.time.Instant.now()));
        });
        String log = CiFailureLog.render(pr, originSha, RUN, "failure", List.of(
                new CiFailureLog.Section(LINUX, "failure", "\n  " + LINE_LINUX + "   \nat java.base/java.net.Socket.read\n"),
                new CiFailureLog.Section(WINDOWS, "failure", LINE_WINDOWS + "\n")), List.of());
        evidence.write(pr, originSha, RUN, new CiEvidence(log, "{\"run_id\":" + RUN + "}\n", "{\"jobs\":[]}\n"));
        Job job = store.job(id).orElseThrow();
        JobInput input = JobInput.of(id, JobKind.CI_ASSESS, bug, job.attempt(), 2, 30, upstreamSha)
                .withBranch("backport/" + bug, originSha)
                .withPr(originSha, pr)
                .withCiRun(RUN, List.of(
                        new JobInput.Feedback("ci", "ci-failure.log"),
                        new JobInput.Feedback("ci", "ci-run.json"),
                        new JobInput.Feedback("ci", "ci-history.json")));
        Map<String, String> files = evidence.launchFiles(pr, originSha, RUN).orElseThrow();
        assertThat(supervisor.launch(new LaunchRequest(input, new WorktreeBase.Detached(originSha), files, Optional.empty())))
                .isEqualTo(LaunchResult.STARTED);
        return id;
    }

    private void awaitLeftRunning(String id) {
        long deadline = System.nanoTime() + PATIENCE.toNanos();
        while (job(id).state() == JobState.RUNNING) {
            assertThat(System.nanoTime()).as("job " + id + " is still running").isLessThan(deadline);
            supervisor.tick();
            if (job(id).state() == JobState.RUNNING) {
                sleep(500);
            }
        }
    }

    private String assessedOutcome(String id) throws IOException {
        List<jchaos.store.Event> assessed = store.eventsOf(job(id).bugId(), 100).stream()
                .filter(e -> EventTypes.CI_ASSESSED.equals(e.type()))
                .filter(e -> e.jobId().filter(id::equals).isPresent())
                .toList();
        assertThat(assessed).hasSize(1);
        return JSON.readTree(assessed.getFirst().detailJson().orElseThrow()).path("outcome").asText();
    }

    private Job job(String id) {
        return store.job(id).orElseThrow();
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
