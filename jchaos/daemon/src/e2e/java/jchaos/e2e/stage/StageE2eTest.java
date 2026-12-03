package jchaos.e2e.stage;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import jchaos.fakes.GitFixture;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.podman.CliPodmanClient;
import jchaos.podman.ContainerState;
import jchaos.stage.StageAcceptance;
import jchaos.stage.StageWorld;
import jchaos.store.Job;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WP3.6, the end-to-end scenario of phase 3: a stage day with <b>rootless Podman</b> running the stub image. The
 * scan, the watcher, the dispatcher, the {@code ContainerSupervisor}, the publisher and the gateway are the real ones
 * ({@link StageWorld}); the containers are real (the stub {@code bob} answers ACCEPT, EXCLUDE and ACCEPT with
 * {@code security: true} for the three fixture bugs, see {@code docker/stub/bob}); GitHub is WireMock.
 *
 * <p>The assertions are {@link StageAcceptance#verify}, the same ones the in-process {@code StageLifecycleTest} makes.
 * Run with {@code ./mvnw verify -Pe2e}. The test fails, it is not skipped, when Podman or git does not work: a green
 * e2e run has to mean that containers ran.
 */
class StageE2eTest {

    private static final String IMAGE = "jchaos-agent:stub";
    /** A fixed clock at midday UTC: a run that crosses 00:00 UTC must not split the day's events. */
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-02T12:00:00Z"), ZoneOffset.UTC);
    private static final Duration PATIENCE = Duration.ofSeconds(150);

    private static String network;

    @TempDir
    Path tmp;

    private StageWorld world;

    @BeforeAll
    static void podmanAndImage() throws Exception {
        GitFixture.assumeGit();
        assertThat(shell(Path.of("."), "podman", "info", "--format", "{{.Host.Security.Rootless}}").strip())
                .as("the e2e tests need rootless podman")
                .isEqualTo("true");
        // Always built: an image left from an earlier phase lacks the triage scenarios of WP3.6. The layer cache
        // makes a rebuild of an unchanged image cheap.
        Path context = Path.of("..").toAbsolutePath().normalize();
        shell(context, "podman", "build", "-q", "-f", "docker/Dockerfile.stub", "-t", IMAGE, ".");
        network = "jchaos-e2e-stage-" + ProcessHandle.current().pid();
        shell(Path.of("."), "podman", "network", "create", "--internal", network);
    }

    @AfterAll
    static void removeNetwork() throws Exception {
        if (network != null) {
            shellStatus(Path.of("."), "podman", "network", "rm", "--force", network);
        }
    }

    @BeforeEach
    void setUp() {
        world = StageWorld.create(
                tmp,
                CLOCK,
                Map.of(
                        "jchaos.image.tag", "stub",
                        "jchaos.network.name", network,
                        "jchaos.limits.memory-gb", "1",
                        "jchaos.timeout.triage", "90s"),
                Duration.ofMillis(500),
                CliPodmanClient::new);
    }

    @AfterEach
    void cleanUp() throws Exception {
        if (world != null) {
            for (ContainerState container : world.podman.listJobContainers()) {
                world.podman.remove(container.name());
            }
            world.close();
        }
    }

    @Test
    void aStageDayRunsTheTriageContainersAndMeetsEveryPhaseThreeAcceptanceCriterion() {
        world.runOneStageDay(PATIENCE);

        StageAcceptance.verify(world);
        for (Job job : world.jobsOfKind(JobKind.TRIAGE)) {
            assertThat(job.state()).isEqualTo(JobState.SUCCEEDED);
            assertThat(job.exitCode()).as(job.bugId()).hasValue(0);
            assertThat(job.resultJson()).get().asString().contains(job.bugId());
        }
        assertThat(world.jobsOfKind(JobKind.TRIAGE)).hasSize(StageWorld.BUGS.size());
        assertThat(world.podman.listJobContainers()).as("every container was removed").isEmpty();
    }

    private static String shell(Path dir, String... command) throws Exception {
        Process process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(240, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("timed out: " + String.join(" ", command));
        }
        assertThat(process.exitValue()).as(String.join(" ", command) + "\n" + output).isZero();
        return output;
    }

    private static int shellStatus(Path dir, String... command) throws Exception {
        Process process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        return process.waitFor();
    }
}
