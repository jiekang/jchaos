package jchaos.podman;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import jchaos.config.EnvSecrets;
import jchaos.fakes.FakeExecutables;
import jchaos.git.DefaultProcessRunner;
import jchaos.git.Mount;
import jchaos.git.ProcessException;
import jchaos.git.ProcessResult;
import jchaos.git.ProcessRunner;
import jchaos.git.ProcessSpec;
import jchaos.model.JobKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** {@link CliPodmanClient} against a fake {@code podman} script on a pinned {@code PATH}: no Podman, no network. */
class CliPodmanClientTest {

    private static final String BOB = "bob-key-\"quoted\"\\slash-VALUE-1234";
    private static final String GITHUB = "ghp_0123456789abcdefABCDEF0123456789abcd";
    private static final String ID = "a".repeat(64);
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path dir;

    private FakeExecutables fakes;
    private CliPodmanClient client;

    @BeforeEach
    void setUp() {
        fakes = FakeExecutables.in(dir);
        ProcessRunner runner = spec -> new DefaultProcessRunner(Clock.systemUTC()).run(fakes.pin(spec));
        client = new CliPodmanClient(runner, new EnvSecrets(Map.of("BOB_API_KEY", BOB, "GITHUB_API_KEY", GITHUB)));
    }

    private void podman(String body) {
        fakes.script("podman", body);
    }

    private List<List<String>> podmanCalls() {
        return fakes.calls("podman").stream().map(FakeExecutables.Call::args).toList();
    }

    // ---- run: golden argument lists

    private static ContainerSpec spec(JobKind kind) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("JOB_KIND", kind.wire());
        env.put("JOBS", "4");
        List<Mount> mounts = List.of(
                new Mount(Path.of("/srv/jchaos/worktrees/J1"), "/workspace/jdk", false),
                new Mount(Path.of("/srv/jchaos/mirror.git/objects"), "/srv/jchaos/mirror.git/objects", true),
                new Mount(Path.of("/srv/jchaos/jobs/J1"), "/workspace/job", false),
                new Mount(Path.of("/srv/jchaos/ccache"), "/workspace/ccache", false));
        if (kind == JobKind.RELEASE) {
            env.put("RELEASE_VERSION", "11.0.34");
            env.put("RELEASE_DATE", "2026-01-20");
            return new ContainerSpec("jchaos-J1", "jchaos-agent:1", "J1", "JDK-8212345", kind, mounts, env,
                    Optional.empty(), false, 4, 9, 4096);
        }
        env.put("BOB_MAX_TURNS", "100");
        env.put("BOB_MAX_COST", "5");
        env.put("HTTPS_PROXY", "http://jchaos-proxy:3128");
        env.put("https_proxy", "http://jchaos-proxy:3128");
        return new ContainerSpec("jchaos-J1", "jchaos-agent:1", "J1", "JDK-8212345", kind, mounts, env,
                Optional.of("jchaos-internal"), true, 4, 9, 4096);
    }

    private static final List<String> HARDENING_AND_LIMITS = List.of(
            "--userns=keep-id:uid=1001,gid=1001",
            "--read-only",
            "--tmpfs", "/tmp:rw,nosuid,mode=1777",
            "--tmpfs", "/home/agent:rw,nosuid,mode=1777",
            "--cap-drop=ALL",
            "--security-opt=no-new-privileges",
            "--cpus", "4", "--memory", "9g", "--pids-limit", "4096");

    private static final List<String> VOLUMES = List.of(
            "--volume", "/srv/jchaos/worktrees/J1:/workspace/jdk:z",
            "--volume", "/srv/jchaos/mirror.git/objects:/srv/jchaos/mirror.git/objects:ro,z",
            "--volume", "/srv/jchaos/jobs/J1:/workspace/job:z",
            "--volume", "/srv/jchaos/ccache:/workspace/ccache:z");

    @SafeVarargs
    private static List<String> concat(List<String>... parts) {
        List<String> all = new ArrayList<>();
        for (List<String> part : parts) {
            all.addAll(part);
        }
        return all;
    }

    @ParameterizedTest
    @EnumSource(value = JobKind.class, names = {"TRIAGE", "AUTHOR", "REVIEW", "FIX"})
    void agentKindsGetTheNetworkTheProxyAndTheSecretByName(JobKind kind) {
        List<String> expected = concat(
                List.of("run", "--detach", "--pull=never", "--name", "jchaos-J1",
                        "--label", "jchaos.job_id=J1", "--label", "jchaos.bug_id=JDK-8212345",
                        "--label", "jchaos.kind=" + kind.wire()),
                HARDENING_AND_LIMITS,
                List.of("--network", "jchaos-internal", "--workdir", "/workspace", "--env", "HOME=/home/agent",
                        "--env", "BOB_MAX_COST=5", "--env", "BOB_MAX_TURNS=100",
                        "--env", "HTTPS_PROXY=http://jchaos-proxy:3128",
                        "--env", "JOBS=4", "--env", "JOB_KIND=" + kind.wire(),
                        "--env", "https_proxy=http://jchaos-proxy:3128",
                        "--env", "BOB_API_KEY"),
                VOLUMES,
                List.of("jchaos-agent:1"));
        assertThat(CliPodmanClient.runArguments(spec(kind))).containsExactlyElementsOf(expected);
    }

    @Test
    void releaseGetsNoNetworkNoSecretAndNoProxy() {
        List<String> expected = concat(
                List.of("run", "--detach", "--pull=never", "--name", "jchaos-J1",
                        "--label", "jchaos.job_id=J1", "--label", "jchaos.bug_id=JDK-8212345",
                        "--label", "jchaos.kind=release"),
                HARDENING_AND_LIMITS,
                List.of("--network", "none", "--workdir", "/workspace", "--env", "HOME=/home/agent",
                        "--env", "JOBS=4", "--env", "JOB_KIND=release",
                        "--env", "RELEASE_DATE=2026-01-20", "--env", "RELEASE_VERSION=11.0.34"),
                VOLUMES,
                List.of("jchaos-agent:1"));
        List<String> actual = CliPodmanClient.runArguments(spec(JobKind.RELEASE));
        assertThat(actual).containsExactlyElementsOf(expected);
        assertThat(String.join(" ", actual)).doesNotContain("BOB_API_KEY").doesNotContain("PROXY").doesNotContain("proxy");
    }

    @Test
    void theArgumentListHasNoCommandAfterTheImage() {
        List<String> args = CliPodmanClient.runArguments(spec(JobKind.AUTHOR));
        assertThat(args.get(args.size() - 1)).isEqualTo("jchaos-agent:1");
    }

    @Test
    void runPassesTheKeyOnlyThroughTheEnvironmentOfPodman() throws IOException {
        podman("printf '%s' \"${BOB_API_KEY-unset}\" > '" + dir.resolve("bobkey") + "'\nprintf '%s\\n' " + ID);

        String id = client.run(spec(JobKind.AUTHOR));

        assertThat(id).isEqualTo(ID);
        assertThat(Files.readString(dir.resolve("bobkey"))).isEqualTo(BOB);
        assertThat(podmanCalls()).hasSize(1);
        assertThat(podmanCalls().get(0)).containsExactlyElementsOf(CliPodmanClient.runArguments(spec(JobKind.AUTHOR)));
        assertThat(String.join("\n", podmanCalls().get(0))).doesNotContain(BOB);
    }

    @Test
    void runOfReleaseGivesPodmanNoKey() throws IOException {
        podman("printf '%s' \"${BOB_API_KEY-unset}\" > '" + dir.resolve("bobkey") + "'\nprintf '%s\\n' " + ID);

        client.run(spec(JobKind.RELEASE));

        assertThat(Files.readString(dir.resolve("bobkey"))).isEqualTo("unset");
    }

    @Test
    void runFailsClearlyWhenTheKeyIsBlankAndNeverStartsPodman() {
        podman("printf '%s\\n' " + ID);
        ProcessRunner runner = spec -> new DefaultProcessRunner(Clock.systemUTC()).run(fakes.pin(spec));
        CliPodmanClient blank = new CliPodmanClient(runner, new jchaos.config.Secrets() {
            @Override
            public String githubApiKey() {
                return GITHUB;
            }

            @Override
            public String bobApiKey() {
                return "  ";
            }
        });

        assertThatThrownBy(() -> blank.run(spec(JobKind.AUTHOR)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BOB_API_KEY");
        assertThat(fakes.calls("podman")).isEmpty();
    }

    @Test
    void runFailureNamesTheCommandNotTheOutput() {
        podman("echo 'Error: name in use' >&2\nexit 125");

        assertThatThrownBy(() -> client.run(spec(JobKind.AUTHOR)))
                .isInstanceOf(ProcessException.class)
                .hasMessageStartingWith("exit 125: podman run")
                .hasMessageNotContaining(BOB)
                .hasMessageNotContaining("name in use");
    }

    @Test
    void runRejectsOutputThatIsNotAContainerId() {
        podman("echo 'not an id'");
        assertThatThrownBy(() -> client.run(spec(JobKind.AUTHOR))).isInstanceOf(IllegalStateException.class);
    }

    // ---- inspect

    private static String inspectJson(String status, boolean running, int exit, boolean oom, String started, String finished)
            throws IOException {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("Status", status);
        state.put("Running", running);
        state.put("ExitCode", exit);
        state.put("OOMKilled", oom);
        state.put("StartedAt", started);
        state.put("FinishedAt", finished);
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("Labels", Map.of("jchaos.job_id", "J1", "jchaos.bug_id", "JDK-8212345", "jchaos.kind", "author"));
        config.put("Env", List.of("BOB_API_KEY=" + BOB, "PATH=/usr/bin", "JOB_KIND=author", "NOTE=token " + GITHUB));
        config.put("CreateCommand", List.of("podman", "run", "--env", "BOB_API_KEY", "--env", "X=" + BOB));
        Map<String, Object> container = new LinkedHashMap<>();
        container.put("Id", ID);
        container.put("Name", "jchaos-J1");
        container.put("State", state);
        container.put("Config", config);
        return JSON.writeValueAsString(List.of(container));
    }

    private void inspectReturns(String json) throws IOException {
        Files.writeString(dir.resolve("inspect.json"), json);
        podman("cat '" + dir.resolve("inspect.json") + "'");
    }

    @Test
    void inspectOfAnExitedContainerCarriesTheExitCodeAndTimes() throws IOException {
        inspectReturns(inspectJson("exited", false, 3, false,
                "2026-11-30T15:03:59.347431193-05:00", "2026-11-30T15:09:00.5-05:00"));

        ContainerState state = client.inspect("jchaos-J1").orElseThrow();

        assertThat(podmanCalls()).containsExactly(List.of("container", "inspect", "jchaos-J1"));
        assertThat(state.containerId()).isEqualTo(ID);
        assertThat(state.name()).isEqualTo("jchaos-J1");
        assertThat(state.running()).isFalse();
        assertThat(state.exitCode()).hasValue(3);
        assertThat(state.oomKilled()).isFalse();
        assertThat(state.startedAt()).hasValue(Instant.parse("2026-11-30T20:03:59.347431193Z"));
        assertThat(state.finishedAt()).hasValue(Instant.parse("2026-11-30T20:09:00.500Z"));
        assertThat(state.labels())
                .containsEntry("jchaos.job_id", "J1")
                .containsEntry("jchaos.bug_id", "JDK-8212345")
                .containsEntry("jchaos.kind", "author");
        assertThat(state.jobId()).hasValue("J1");
    }

    @Test
    void inspectOfAnOomKilledContainerSaysSo() throws IOException {
        inspectReturns(inspectJson("exited", false, 137, true, "2026-11-30T15:03:59Z", "2026-11-30T15:04:59Z"));
        ContainerState state = client.inspect("jchaos-J1").orElseThrow();
        assertThat(state.oomKilled()).isTrue();
        assertThat(state.exitCode()).hasValue(137);
    }

    @Test
    void aRunningContainerHasNoExitCodeAndNoFinishTime() throws IOException {
        inspectReturns(inspectJson("running", true, 0, false, "2026-11-30T15:03:59Z", "0001-01-01T00:00:00Z"));
        ContainerState state = client.inspect("jchaos-J1").orElseThrow();
        assertThat(state.running()).isTrue();
        assertThat(state.exitCode()).isEmpty();
        assertThat(state.finishedAt()).isEmpty();
        assertThat(state.startedAt()).isPresent();
    }

    @Test
    void aCreatedContainerHasNotExitedWhateverItsExitCodeSays() throws IOException {
        inspectReturns(inspectJson("created", false, 0, false, "0001-01-01T00:00:00Z", "0001-01-01T00:00:00Z"));
        ContainerState state = client.inspect("jchaos-J1").orElseThrow();
        assertThat(state.running()).isFalse();
        assertThat(state.exitCode()).isEmpty();
        assertThat(state.startedAt()).isEmpty();
        assertThat(state.finishedAt()).isEmpty();
    }

    @Test
    void aMissingContainerIsEmptyNotAnError() {
        podman("echo 'Error: no such container jchaos-J1' >&2\nexit 125");
        assertThat(client.inspect("jchaos-J1")).isEmpty();
        assertThat(client.inspectJson("jchaos-J1")).isEmpty();
    }

    @Test
    void anotherInspectFailureIsAnError() {
        podman("echo 'Error: cannot connect to the Podman socket' >&2\nexit 125");
        assertThatThrownBy(() -> client.inspect("jchaos-J1")).isInstanceOf(ProcessException.class);
        assertThatThrownBy(() -> client.inspectJson("jchaos-J1")).isInstanceOf(ProcessException.class);
    }

    @Test
    void inspectOutputThatIsNotJsonFailsWithoutEchoingIt() {
        podman("echo 'garbage " + "secret-looking-text'");
        assertThatThrownBy(() -> client.inspect("jchaos-J1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("secret-looking-text")
                .hasNoCause();
    }

    @Test
    void anEmptyInspectArrayIsNoContainer() throws IOException {
        inspectReturns("[]");
        assertThat(client.inspect("jchaos-J1")).isEmpty();
    }

    @Test
    void containerReferencesThatCouldBeOptionsAreRefused() {
        podman("exit 0");
        for (String bad : new String[] {"--all", "-x", "a b", "a;b", "", "a/b"}) {
            assertThatThrownBy(() -> client.inspect(bad)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.kill(bad)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.remove(bad)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(fakes.calls("podman")).isEmpty();
    }

    // ---- inspectJson: the secret never reaches the saved JSON

    @Test
    void inspectJsonNeverContainsTheSecretsInAnyForm() throws IOException {
        inspectReturns(inspectJson("exited", false, 0, false, "2026-11-30T15:03:59Z", "2026-11-30T15:04:59Z"));

        String saved = client.inspectJson("jchaos-J1").orElseThrow();

        assertThat(saved).doesNotContain(BOB).doesNotContain(GITHUB);
        // not even the JSON-escaped form of the key: the document is edited as a document, not as text
        assertThat(saved).doesNotContain(JSON.writeValueAsString(BOB).replaceAll("^\"|\"$", ""));
        var root = JSON.readTree(saved);
        var env = root.get(0).path("Config").path("Env");
        assertThat(env.get(0).asText()).isEqualTo("BOB_API_KEY=");
        assertThat(env.get(1).asText()).isEqualTo("PATH=/usr/bin");
        assertThat(env.get(3).asText()).isEqualTo("NOTE=token ***");
        assertThat(root.get(0).path("Config").path("CreateCommand").get(5).asText()).isEqualTo("X=***");
        assertThat(root.get(0).path("Config").path("Labels").path("jchaos.job_id").asText()).isEqualTo("J1");
    }

    @Test
    void inspectJsonBlanksTheKeyVariableEvenWhenItsValueIsNotKnown() throws IOException {
        inspectReturns(inspectJson("exited", false, 0, false, "2026-11-30T15:03:59Z", "2026-11-30T15:04:59Z"));
        ProcessRunner runner = spec -> new DefaultProcessRunner(Clock.systemUTC()).run(fakes.pin(spec));
        CliPodmanClient without = new CliPodmanClient(runner, new EnvSecrets(Map.of()));

        String saved = without.inspectJson("jchaos-J1").orElseThrow();

        assertThat(saved).doesNotContain(BOB);
        assertThat(JSON.readTree(saved).get(0).path("Config").path("Env").get(0).asText()).isEqualTo("BOB_API_KEY=");
    }

    @Test
    void inspectJsonBlanksTheGitHubAppVariables() throws IOException {
        String clientId = "Iv23liSecretClientId";
        String keyFile = "/home/u/.config/jchaos/github-app.pem";
        inspectReturns(inspectJson("exited", false, 0, false, "2026-11-30T15:03:59Z", "2026-11-30T15:04:59Z")
                .replace("\"PATH=/usr/bin\"", "\"GITHUB_APP_CLIENT_ID=" + clientId + "\","
                        + "\"GITHUB_APP_INSTALLATION_ID=4242\","
                        + "\"GITHUB_APP_PRIVATE_KEY_FILE=" + keyFile + "\""));

        String saved = client.inspectJson("jchaos-J1").orElseThrow();

        var env = JSON.readTree(saved).get(0).path("Config").path("Env");
        assertThat(env.get(1).asText()).isEqualTo("GITHUB_APP_CLIENT_ID=");
        assertThat(env.get(2).asText()).isEqualTo("GITHUB_APP_INSTALLATION_ID=");
        assertThat(env.get(3).asText()).isEqualTo("GITHUB_APP_PRIVATE_KEY_FILE=");
        assertThat(saved).doesNotContain(clientId).doesNotContain(keyFile);
    }

    @ParameterizedTest
    @EnumSource(JobKind.class)
    void noContainerGetsTheGitHubAppVariablesOrTheKeyFile(JobKind kind) {
        List<String> arguments = CliPodmanClient.runArguments(spec(kind));

        assertThat(String.join(" ", arguments)).doesNotContain("GITHUB_APP").doesNotContain(".pem");
        assertThat(arguments).noneMatch(a -> a.contains("/.config/jchaos"));
    }

    // ---- kill and remove

    @Test
    void killSendsSigkillAndNothingElseWhenItWorks() {
        podman("exit 0");
        client.kill("jchaos-J1");
        assertThat(podmanCalls()).containsExactly(List.of("kill", "--signal", "SIGKILL", "jchaos-J1"));
    }

    @Test
    void killOfAMissingContainerIsNotAnError() {
        podman("case \"$1\" in\n  kill|container) echo 'Error: no such container jchaos-J1' >&2; exit 125;;\nesac");
        client.kill("jchaos-J1");
        assertThat(podmanCalls()).containsExactly(
                List.of("kill", "--signal", "SIGKILL", "jchaos-J1"), List.of("container", "inspect", "jchaos-J1"));
    }

    @Test
    void killOfAStoppedContainerIsNotAnError() throws IOException {
        Files.writeString(dir.resolve("inspect.json"),
                inspectJson("exited", false, 0, false, "2026-11-30T15:03:59Z", "2026-11-30T15:04:59Z"));
        podman("case \"$1\" in\n  kill) echo 'Error: can only kill running containers' >&2; exit 125;;\n  *) cat '"
                + dir.resolve("inspect.json") + "';;\nesac");
        client.kill("jchaos-J1");
    }

    @Test
    void killThatFailsOnARunningContainerIsAnError() throws IOException {
        Files.writeString(dir.resolve("inspect.json"),
                inspectJson("running", true, 0, false, "2026-11-30T15:03:59Z", "0001-01-01T00:00:00Z"));
        podman("case \"$1\" in\n  kill) echo 'Error: boom' >&2; exit 125;;\n  *) cat '" + dir.resolve("inspect.json")
                + "';;\nesac");
        assertThatThrownBy(() -> client.kill("jchaos-J1"))
                .isInstanceOf(ProcessException.class)
                .hasMessageStartingWith("exit 125: podman kill");
    }

    @Test
    void removeForcesAndIgnoresAMissingContainer() {
        podman("exit 0");
        client.remove("jchaos-J1");
        assertThat(podmanCalls()).containsExactly(List.of("rm", "--force", "--ignore", "jchaos-J1"));
    }

    @Test
    void removeFailureIsAnError() {
        podman("exit 125");
        assertThatThrownBy(() -> client.remove("jchaos-J1")).isInstanceOf(ProcessException.class);
    }

    // ---- logs

    @Test
    void saveLogsWritesStdoutThenStderrMaskedWithOwnerOnlyMode() throws IOException {
        podman("echo \"out line key=" + "$BOB_API_KEY" + "\"\necho 'err line " + GITHUB + "' >&2\n");
        Path target = dir.resolve("container-stderr.log");

        client.saveLogs("jchaos-J1", target);

        assertThat(podmanCalls()).containsExactly(List.of("logs", "jchaos-J1"));
        String text = Files.readString(target);
        assertThat(text).doesNotContain(BOB).doesNotContain(GITHUB);
        assertThat(text).isEqualTo("out line key=***\nerr line ***\n");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(target))).isEqualTo("rw-------");
    }

    @Test
    void saveLogsDoesNotWriteThroughASymbolicLinkPlantedByTheAgent() throws IOException {
        podman("echo 'hello'");
        Path victim = Files.writeString(dir.resolve("victim"), "keep me");
        Path target = dir.resolve("container-stderr.log");
        Files.createSymbolicLink(target, victim);

        client.saveLogs("jchaos-J1", target);

        assertThat(Files.readString(victim)).isEqualTo("keep me");
        assertThat(Files.isSymbolicLink(target)).isFalse();
        assertThat(Files.readString(target)).isEqualTo("hello\n");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(target))).isEqualTo("rw-------");
        try (var files = Files.list(dir)) {
            assertThat(files.map(p -> p.getFileName().toString())).noneMatch(n -> n.contains(".tmp-"));
        }
    }

    @Test
    void saveLogsOfAMissingContainerFailsAndWritesNothing() {
        podman("echo 'Error: no such container jchaos-J1' >&2\nexit 125");
        Path target = dir.resolve("container-stderr.log");
        assertThatThrownBy(() -> client.saveLogs("jchaos-J1", target)).isInstanceOf(ProcessException.class);
        assertThat(target).doesNotExist();
    }

    // ---- list

    @Test
    void listJobContainersInspectsEachAndSkipsOneThatVanished() throws IOException {
        String other = "b".repeat(64);
        Files.writeString(dir.resolve("inspect.json"),
                inspectJson("exited", false, 0, false, "2026-11-30T15:03:59Z", "2026-11-30T15:04:59Z"));
        podman("case \"$1\" in\n"
                + "  ps) printf '%s\\n%s\\n\\n' " + ID + " " + other + ";;\n"
                + "  container) if [ \"$3\" = " + other + " ]; then echo 'Error: no such container' >&2; exit 125; fi; cat '"
                + dir.resolve("inspect.json") + "';;\n"
                + "esac");

        List<ContainerState> states = client.listJobContainers();

        assertThat(states).hasSize(1);
        assertThat(states.get(0).jobId()).hasValue("J1");
        assertThat(podmanCalls()).containsExactly(
                List.of("ps", "--all", "--quiet", "--no-trunc", "--filter", "label=jchaos.job_id"),
                List.of("container", "inspect", ID),
                List.of("container", "inspect", other));
    }

    @Test
    void listJobContainersWithNoneIsEmpty() {
        podman("exit 0");
        assertThat(client.listJobContainers()).isEmpty();
    }

    @Test
    void listJobContainersRefusesOutputThatIsNotIds() {
        podman("echo '--all'");
        assertThatThrownBy(() -> client.listJobContainers()).isInstanceOf(IllegalStateException.class);
    }

    // ---- images

    @Test
    void imageExistsReadsTheExitCode() {
        podman("exit 0");
        assertThat(client.imageExists("jchaos-agent:1")).isTrue();
        assertThat(podmanCalls()).containsExactly(List.of("image", "exists", "jchaos-agent:1"));

        podman("exit 1");
        assertThat(client.imageExists("jchaos-agent:1")).isFalse();

        podman("echo 'Error: boom' >&2\nexit 125");
        assertThatThrownBy(() -> client.imageExists("jchaos-agent:1")).isInstanceOf(ProcessException.class);
    }

    @Test
    void imageLabelReadsConfigLabelsThenTopLevelLabels() throws IOException {
        Files.writeString(dir.resolve("image.json"), JSON.writeValueAsString(List.of(Map.of(
                "Config", Map.of("Labels", Map.of("jchaos.bob-version", "1.2.3")),
                "Labels", Map.of("other", "x")))));
        podman("cat '" + dir.resolve("image.json") + "'");

        assertThat(client.imageLabel("jchaos-agent:1", PodmanClient.LABEL_BOB_VERSION)).hasValue("1.2.3");
        assertThat(client.imageLabel("jchaos-agent:1", "other")).hasValue("x");
        assertThat(client.imageLabel("jchaos-agent:1", "absent")).isEmpty();
        assertThat(podmanCalls().get(0)).containsExactly("image", "inspect", "jchaos-agent:1");
    }

    @Test
    void imageLabelOfAnImageWithoutLabelsOrWithoutTheImageIsEmpty() throws IOException {
        Files.writeString(dir.resolve("image.json"), "[{\"Config\":{\"Labels\":null},\"Labels\":null}]");
        podman("cat '" + dir.resolve("image.json") + "'");
        assertThat(client.imageLabel("jchaos-agent:1", "x")).isEmpty();

        podman("echo 'Error: jchaos-agent:1: image not known' >&2\nexit 125");
        assertThat(client.imageLabel("jchaos-agent:1", "x")).isEmpty();
    }

    @Test
    void imageNamesAndLabelsThatCouldBeOptionsAreRefused() {
        podman("exit 0");
        assertThatThrownBy(() -> client.imageExists("--all")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.imageLabel("-x", "a")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.imageLabel("img:1", "a=b")).isInstanceOf(IllegalArgumentException.class);
        assertThat(fakes.calls("podman")).isEmpty();
    }

    // ---- podmanWorks

    @Test
    void podmanWorksIsPodmanInfo() {
        podman("exit 0");
        assertThat(client.podmanWorks()).isTrue();
        assertThat(podmanCalls()).containsExactly(List.of("info"));

        podman("echo 'Error: cannot' >&2\nexit 125");
        assertThat(client.podmanWorks()).isFalse();
    }

    @Test
    void podmanWorksIsFalseWhenPodmanIsNotInstalled() throws IOException {
        podman("exit 0");
        Files.delete(fakes.bin().resolve("podman"));
        assertThat(client.podmanWorks()).isFalse();
    }

    // ---- timeouts and secrets on every call

    @Test
    void everyCallHasItsOwnExplicitTimeout() throws IOException {
        List<ProcessSpec> specs = new ArrayList<>();
        String inspect = inspectJson("exited", false, 0, false, "2026-11-30T15:03:59Z", "2026-11-30T15:04:59Z");
        ProcessRunner recording = spec -> {
            specs.add(spec);
            String stdout = switch (spec.command().get(1)) {
                case "run" -> ID + "\n";
                case "ps" -> ID + "\n";
                case "container" -> inspect;
                case "network" -> "[{\"internal\":true}]";
                case "image" -> spec.command().get(2).equals("inspect") ? "[{}]" : "";
                default -> "";
            };
            return new ProcessResult(0, stdout, "", false, false, Duration.ZERO);
        };
        CliPodmanClient c = new CliPodmanClient(recording, new EnvSecrets(Map.of("BOB_API_KEY", BOB, "GITHUB_API_KEY", GITHUB)));

        c.run(spec(JobKind.AUTHOR));
        c.inspect("n");
        c.inspectJson("n");
        c.kill("n");
        c.remove("n");
        c.saveLogs("n", dir.resolve("log"));
        c.listJobContainers();
        c.imageExists("i:1");
        c.imageLabel("i:1", "l");
        c.podmanWorks();
        c.checkEgress("i:1", "net", "http://p:3128", "a.example", "b.example");

        assertThat(specs).allSatisfy(spec -> assertThat(spec.timeout()).isBetween(Duration.ofSeconds(30), Duration.ofSeconds(120)));
        assertThat(specs.get(0).timeout()).isEqualTo(Duration.ofSeconds(120)); // run
        assertThat(specs.stream().filter(s -> s.command().get(1).equals("rm")).findFirst().orElseThrow().timeout())
                .isEqualTo(Duration.ofSeconds(60));
        assertThat(specs.stream().filter(s -> s.command().get(1).equals("logs")).findFirst().orElseThrow().timeout())
                .isEqualTo(Duration.ofSeconds(60));
        for (String quick : List.of("kill", "info", "ps", "exists")) {
            assertThat(specs.stream().filter(s -> s.command().contains(quick)).findFirst().orElseThrow().timeout())
                    .isEqualTo(Duration.ofSeconds(30));
        }
    }

    @Test
    void theKeyIsASecretEnvironmentVariableOfRunAndLogsOnly() {
        List<ProcessSpec> specs = new ArrayList<>();
        ProcessRunner recording = spec -> {
            specs.add(spec);
            return new ProcessResult(0, spec.command().get(1).equals("run") ? ID : "", "", false, false, Duration.ZERO);
        };
        CliPodmanClient c = new CliPodmanClient(recording, new EnvSecrets(Map.of("BOB_API_KEY", BOB, "GITHUB_API_KEY", GITHUB)));

        c.run(spec(JobKind.AUTHOR));
        c.saveLogs("n", dir.resolve("log"));
        c.remove("n");

        assertThat(specs.get(0).secretEnvNames()).containsExactly("BOB_API_KEY");
        assertThat(specs.get(0).env()).containsEntry("BOB_API_KEY", BOB);
        assertThat(specs.get(1).secretEnvNames()).containsExactly("BOB_API_KEY");
        assertThat(specs.get(2).env()).isEmpty();
        // the GitHub key goes to no process at all
        assertThat(specs).allSatisfy(s -> assertThat(s.env().values()).doesNotContain(GITHUB));
        assertThat(specs).allSatisfy(s -> assertThat(String.join(" ", s.command())).doesNotContain(BOB).doesNotContain(GITHUB));
    }

    // ---- egress check

    private static final String CURL_TAIL = "--silent --show-error --head --max-time 15 --output /dev/null";

    private static List<String> probe(String host) {
        return List.of("run", "--rm", "--pull=never", "--network", "jchaos-internal", "--read-only", "--cap-drop=ALL",
                "--security-opt=no-new-privileges", "--env", "HTTPS_PROXY=http://jchaos-proxy:3128",
                "--env", "https_proxy=http://jchaos-proxy:3128", "--entrypoint", "curl", "jchaos-agent:1",
                "--silent", "--show-error", "--head", "--max-time", "15", "--output", "/dev/null", "https://" + host + "/");
    }

    private EgressCheck egress() {
        return client.checkEgress("jchaos-agent:1", "jchaos-internal", "http://jchaos-proxy:3128", "bugs.openjdk.org", "example.org");
    }

    /** A fake podman: the network is {@code internal}; curl exits with the code for the host in the last argument. */
    private void podmanForEgress(boolean internal, int allowedExit, int deniedExit) {
        podman("case \"$1\" in\n"
                + "  network) if [ \"$2\" = inspect ]; then echo '[{\"name\":\"jchaos-internal\",\"internal\":" + internal + "}]'; fi;;\n"
                + "  run) for last; do :; done\n"
                + "    case \"$last\" in\n"
                + "      https://bugs.openjdk.org/) exit " + allowedExit + ";;\n"
                + "      *) exit " + deniedExit + ";;\n"
                + "    esac;;\n"
                + "esac");
    }

    @Test
    void egressChecksTheInternalNetworkAndTwoProbesWithExactArguments() {
        podmanForEgress(true, 0, 56);

        EgressCheck check = egress();

        assertThat(check).isEqualTo(new EgressCheck(true, true, true));
        assertThat(check.ok()).isTrue();
        assertThat(podmanCalls()).containsExactly(
                List.of("network", "inspect", "jchaos-internal"), probe("bugs.openjdk.org"), probe("example.org"));
        assertThat(String.join(" ", probe("x"))).contains(CURL_TAIL);
    }

    @Test
    void anEgressPathThatLetsTheDeniedHostThroughFails() {
        podmanForEgress(true, 0, 0);
        EgressCheck check = egress();
        assertThat(check).isEqualTo(new EgressCheck(true, true, false));
        assertThat(check.ok()).isFalse();
    }

    @Test
    void anEgressPathThatBlocksTheAllowedHostFails() {
        podmanForEgress(true, 56, 56);
        assertThat(egress()).isEqualTo(new EgressCheck(true, false, true));
    }

    @Test
    void aNetworkThatIsNotInternalStartsNoContainer() {
        podmanForEgress(false, 0, 0);
        assertThat(egress()).isEqualTo(new EgressCheck(false, false, false));
        assertThat(podmanCalls()).containsExactly(List.of("network", "inspect", "jchaos-internal"));
    }

    @Test
    void aMissingNetworkStartsNoContainer() {
        podman("echo 'Error: network not found' >&2\nexit 125");
        assertThat(egress()).isEqualTo(new EgressCheck(false, false, false));
        assertThat(podmanCalls()).hasSize(1);
    }

    @Test
    void anImageWithoutCurlIsNeitherReachableNorRefused() {
        podmanForEgress(true, 127, 127);
        EgressCheck check = egress();
        assertThat(check).isEqualTo(new EgressCheck(true, false, false));
        assertThat(check.ok()).isFalse();
    }

    @Test
    void aProxyThatCannotBeReachedIsNotReportedAsHealthy() {
        podmanForEgress(true, 7, 7); // curl: failed to connect to the proxy
        assertThat(egress().ok()).isFalse();
    }

    @Test
    void egressInputsAreValidatedBeforeAnythingRuns() {
        podman("exit 0");
        String img = "jchaos-agent:1";
        String net = "jchaos-internal";
        String ok = "http://jchaos-proxy:3128";
        for (String proxy : new String[] {
            "http://user:pw@jchaos-proxy:3128", "http://user@jchaos-proxy:3128", "ftp://jchaos-proxy:3128",
            "jchaos-proxy:3128", "http://jchaos-proxy:3128/path", "http://jchaos-proxy:3128?x=1", "http://jchaos-proxy:3128#f",
            "http://jchaos-proxy:3128 --x", "http://", "", "file:///etc/passwd", "http://jchaos-proxy:3128\n--env=X=1"
        }) {
            assertThatThrownBy(() -> client.checkEgress(img, net, proxy, "a.example", "b.example"))
                    .as(proxy)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("pw");
        }
        for (String host : new String[] {"", "-x", "a b", "a/b", "a.example/../x", "a;b", "a@b", "a:443", "a\nb"}) {
            assertThatThrownBy(() -> client.checkEgress(img, net, ok, host, "b.example")).as(host).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.checkEgress(img, net, ok, "a.example", host)).as(host).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> client.checkEgress(img, "--internal", ok, "a.example", "b.example"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.checkEgress("--rm", net, ok, "a.example", "b.example"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(fakes.calls("podman")).isEmpty();
    }

    @Test
    void httpsProxiesAreAccepted() {
        podmanForEgress(true, 0, 56);
        assertThat(client.checkEgress("jchaos-agent:1", "jchaos-internal", "https://jchaos-proxy:3128", "bugs.openjdk.org", "example.org").ok())
                .isTrue();
    }

    @Test
    void aTimedOutProbeIsNotARefusal() {
        podman("case \"$1\" in\n  network) echo '[{\"internal\":true}]';;\n  run) sleep 30;;\nesac");
        ProcessRunner fast = spec -> {
            ProcessSpec shortened = new ProcessSpec(spec.command(), spec.workingDir(), spec.env(), spec.secretEnvNames(),
                    spec.stdin(), spec.command().get(1).equals("run") ? Duration.ofMillis(300) : spec.timeout(), spec.maxOutputBytes());
            return new DefaultProcessRunner(Clock.systemUTC()).run(fakes.pin(shortened));
        };
        CliPodmanClient c = new CliPodmanClient(fast, new EnvSecrets(Map.of()));
        assertThat(c.checkEgress("jchaos-agent:1", "jchaos-internal", "http://jchaos-proxy:3128", "a.example", "b.example"))
                .isEqualTo(new EgressCheck(true, false, false));
    }
}
