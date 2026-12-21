package jchaos.agent;

import static jchaos.fakes.GitFixture.git;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import jchaos.fakes.FakeExecutables;
import jchaos.fakes.GitFixture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code jchaos/scripts/agent-entrypoint.sh} (implementation guide 13.3.1) against a fake {@code bob} and a real git
 * workspace: no container, no network, no secret.
 */
class AgentEntrypointTest {

    private static final Path SCRIPT = Path.of("..", "scripts", "agent-entrypoint.sh").toAbsolutePath().normalize();
    private static final String KEY = "test-key-0123456789";

    @TempDir
    Path dir;

    private Path root;
    private Path workspaceRoot;
    private Path jdk;
    private Path jobDir;
    private Path home;
    private FakeExecutables fakes;
    private String base;

    @BeforeEach
    void setUp() throws IOException {
        GitFixture.assumeGit();
        root = Files.createDirectories(dir.resolve("opt"));
        Files.createDirectories(root.resolve("prompts"));
        for (String kind : List.of("triage", "author", "review", "fix", "ci-assess")) {
            Files.writeString(root.resolve("prompts").resolve(kind + ".md"), "prompt for " + kind + "\n");
        }
        workspaceRoot = Files.createDirectories(dir.resolve("workspace"));
        jdk = Files.createDirectories(workspaceRoot.resolve("jdk"));
        jobDir = Files.createDirectories(workspaceRoot.resolve("job"));
        Files.createDirectories(workspaceRoot.resolve("skills"));
        home = Files.createDirectories(dir.resolve("home"));
        git(jdk, "init", "--quiet", "--initial-branch=master");
        git(jdk, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "--quiet", "--allow-empty", "-m", "base");
        base = git(jdk, "rev-parse", "HEAD").strip();
        Files.writeString(jobDir.resolve("job.json"), "{\"base_sha\": \"" + base + "\"}");
        fakes = FakeExecutables.in(dir);
        // Records its arguments, stdin and the key it sees, and commits when asked to.
        fakes.script(
                "bob",
                "cat > '" + dir.resolve("stdin") + "'\n"
                        + "echo \"key=$BOB_API_KEY\" > '" + dir.resolve("seen") + "'\n"
                        + "echo '{\"type\":\"result\"}'\n"
                        + "echo 'to stderr' >&2\n"
                        + "if [ -n \"${FAKE_COMMIT:-}\" ]; then git -C '" + jdk + "' -c user.name=t -c user.email=t@t commit --quiet --allow-empty -m change; fi\n"
                        + "exit \"${FAKE_EXIT:-0}\"");
    }

    private record Run(int exit, String output) {}

    private Run run(Map<String, String> overrides) throws Exception {
        Map<String, String> env = new HashMap<>();
        env.put("JCHAOS_ROOT", root.toString());
        env.put("WORKSPACE_DIR", workspaceRoot.toString());
        env.put("HOME", home.toString());
        env.put("PATH", fakes.bin() + ":/usr/bin:/bin");
        env.put("JOB_KIND", "author");
        env.put("BOB_API_KEY", KEY);
        env.put("BOB_MAX_TURNS", "40");
        env.put("BOB_MAX_COST", "12.5");
        env.putAll(overrides);
        env.values().removeIf(v -> v == null);
        ProcessBuilder builder = new ProcessBuilder("bash", SCRIPT.toString()).redirectErrorStream(true);
        builder.environment().clear();
        builder.environment().putAll(env);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes());
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        return new Run(process.exitValue(), output);
    }

    private Map<String, String> with(String key, String value) {
        Map<String, String> map = new HashMap<>();
        map.put(key, value);
        return map;
    }

    @Test
    void runsBobWithTheDocumentedArgumentsAndThePromptOnStdin() throws Exception {
        Run result = run(Map.of());

        assertThat(result.exit()).isZero();
        assertThat(fakes.calls("bob")).hasSize(1);
        assertThat(fakes.calls("bob").get(0).args())
                .containsExactly("run", "--mode", "agent", "--trust", "--accept-license", "--format", "stream-json",
                        "--max-turns", "40", "--max-cost", "12.5");
        assertThat(fakes.calls("bob").get(0).workingDir()).isEqualTo(workspaceRoot.toRealPath());
        assertThat(Files.readString(dir.resolve("stdin"))).isEqualTo("prompt for author\n");
        assertThat(Files.readString(jobDir.resolve("bob.jsonl"))).isEqualTo("{\"type\":\"result\"}\n");
        assertThat(Files.readString(jobDir.resolve("agent.log"))).contains("to stderr");
        assertThat(result.output()).contains("to stderr");
        assertThat(Files.readString(dir.resolve("seen"))).contains(KEY);
        assertThat(result.output()).doesNotContain(KEY);
        assertThat(Files.isSymbolicLink(home.resolve(".bob/skills"))).isTrue();
        assertThat(Files.readSymbolicLink(home.resolve(".bob/skills"))).isEqualTo(workspaceRoot.resolve("skills"));
        assertThat(jobDir.resolve("result.json")).doesNotExist();
    }

    @Test
    void bobsStderrReachesTheContainersStderrAndTheAgentLogBeforeTheEntrypointExits() throws Exception {
        fakes.script("bob", "cat > /dev/null\necho 'Error: Request Failed. Invalid or expired API key.' >&2\nexit 1");

        Run result = run(Map.of());

        assertThat(result.exit()).isEqualTo(1);
        assertThat(result.output()).isEqualTo("Error: Request Failed. Invalid or expired API key.\n");
        assertThat(Files.readString(jobDir.resolve("agent.log"))).isEqualTo("Error: Request Failed. Invalid or expired API key.\n");
        assertThat(Files.readString(jobDir.resolve("bob.jsonl"))).isEmpty();
    }

    @Test
    void anAuthorJobWithCommitsGetsABundleOfBaseToHead() throws Exception {
        Run result = run(with("FAKE_COMMIT", "1"));

        assertThat(result.exit()).isZero();
        Path bundle = jobDir.resolve("result.bundle");
        assertThat(bundle).exists();
        assertThat(git(jdk, "bundle", "list-heads", bundle.toString()))
                .contains(git(jdk, "rev-parse", "HEAD").strip());
        assertThat(git(jdk, "bundle", "list-heads", bundle.toString())).contains("HEAD");
        assertThat(Files.readString(bundle, java.nio.charset.StandardCharsets.ISO_8859_1).lines().filter(l -> l.startsWith("-")).findFirst().orElse("")).contains(base);
    }

    @Test
    void aFixJobGetsABundleToo() throws Exception {
        assertThat(run(Map.of("JOB_KIND", "fix", "FAKE_COMMIT", "1")).exit()).isZero();
        assertThat(jobDir.resolve("result.bundle")).exists();
    }

    @Test
    void noCommitsMeansNoBundleAndStillSuccess() throws Exception {
        assertThat(run(Map.of()).exit()).isZero();
        assertThat(jobDir.resolve("result.bundle")).doesNotExist();
    }

    @Test
    void otherKindsNeverMakeABundle() throws Exception {
        for (String kind : List.of("triage", "review")) {
            assertThat(run(Map.of("JOB_KIND", kind, "FAKE_COMMIT", "1")).exit()).isZero();
            assertThat(jobDir.resolve("result.bundle")).as(kind).doesNotExist();
        }
    }

    @Test
    void aCiAssessJobRunsBobWithItsPromptAndNeverMakesABundle() throws Exception {
        // A ci-assess job.json has no usable base_sha for the bundle, and a commit by the agent must not reach the daemon.
        Files.writeString(jobDir.resolve("job.json"), "{\"kind\": \"ci-assess\", \"base_sha\": \"--output=/tmp/x\"}");

        Run result = run(Map.of("JOB_KIND", "ci-assess", "FAKE_COMMIT", "1"));

        assertThat(result.exit()).isZero();
        assertThat(fakes.calls("bob")).hasSize(1);
        assertThat(Files.readString(dir.resolve("stdin"))).isEqualTo("prompt for ci-assess\n");
        assertThat(jobDir.resolve("result.bundle")).doesNotExist();
        assertThat(jobDir.resolve("result.json")).doesNotExist();
        assertThat(Files.readString(jobDir.resolve("bob.jsonl"))).isEqualTo("{\"type\":\"result\"}\n");
    }

    @Test
    void aCiAssessJobNeedsTheKeyAndItsPromptLikeTheOtherAgentKinds() throws Exception {
        assertThat(run(Map.of("JOB_KIND", "ci-assess", "BOB_API_KEY", "")).exit()).isEqualTo(64);
        Files.delete(root.resolve("prompts/ci-assess.md"));
        assertThat(run(with("JOB_KIND", "ci-assess")).exit()).isEqualTo(64);
        assertThat(run(with("JOB_KIND", "ci_assess")).exit()).isEqualTo(64);
        assertThat(fakes.calls("bob")).isEmpty();
    }

    @Test
    void aCiAssessJobPassesBobsExitStatusOn() throws Exception {
        assertThat(run(Map.of("JOB_KIND", "ci-assess", "FAKE_EXIT", "3")).exit()).isEqualTo(3);
    }

    @Test
    void bobsExitStatusIsTheExitStatusAndNoBundleIsMade() throws Exception {
        Run result = run(Map.of("FAKE_EXIT", "3", "FAKE_COMMIT", "1"));

        assertThat(result.exit()).isEqualTo(3);
        assertThat(jobDir.resolve("result.bundle")).doesNotExist();
    }

    @Test
    void refusesToStartWithoutTheKeyOrWithBadInput() throws Exception {
        assertThat(run(with("BOB_API_KEY", "")).exit()).isEqualTo(64);
        assertThat(run(with("BOB_API_KEY", null)).exit()).isEqualTo(64);
        assertThat(run(with("JOB_KIND", "deploy")).exit()).isEqualTo(64);
        assertThat(run(with("JOB_KIND", null)).exit()).isEqualTo(64);
        assertThat(run(with("BOB_MAX_TURNS", "40; rm")).exit()).isEqualTo(64);
        assertThat(run(with("BOB_MAX_COST", "-1")).exit()).isEqualTo(64);
        assertThat(run(with("BOB_MAX_COST", null)).exit()).isEqualTo(64);
        assertThat(fakes.calls("bob")).isEmpty();
    }

    @Test
    void refusesAKindWithoutAPromptTemplate() throws Exception {
        Files.delete(root.resolve("prompts/review.md"));

        assertThat(run(with("JOB_KIND", "review")).exit()).isEqualTo(64);
        assertThat(fakes.calls("bob")).isEmpty();
    }

    @Test
    void aBadBaseShaFailsTheJobInsteadOfReachingGit() throws Exception {
        Files.writeString(jobDir.resolve("job.json"), "{\"base_sha\": \"--output=/tmp/x\"}");

        Run result = run(with("FAKE_COMMIT", "1"));

        assertThat(result.exit()).isEqualTo(64);
        assertThat(jobDir.resolve("result.bundle")).doesNotExist();
    }

    @Test
    void theReleaseKindRunsReleaseShAndNothingElse() throws Exception {
        Path scripts = Files.createDirectories(root.resolve("scripts"));
        Path release = scripts.resolve("release.sh");
        Files.writeString(release, "#!/bin/bash\necho \"release ran key=${BOB_API_KEY:-none}\"\nexit 7\n");
        Files.setPosixFilePermissions(release, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));

        Run result = run(Map.of("JOB_KIND", "release", "BOB_API_KEY", "", "BOB_MAX_TURNS", "x"));

        assertThat(result.exit()).isEqualTo(7);
        assertThat(result.output()).contains("release ran key=none");
        assertThat(fakes.calls("bob")).isEmpty();
        assertThat(home.resolve(".bob")).doesNotExist();
    }

    @Test
    void anAgentHookInTheWorkspaceDoesNotRunDuringTheBundle() throws Exception {
        Path hooks = Files.createDirectories(jdk.resolve(".git/hooks"));
        Path marker = dir.resolve("hook-ran");
        Path hook = hooks.resolve("reference-transaction");
        Files.writeString(hook, "#!/bin/sh\ntouch '" + marker + "'\n");
        Files.setPosixFilePermissions(hook, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.writeString(
                jdk.resolve(".git/config"),
                Files.readString(jdk.resolve(".git/config")) + "[core]\n\tfsmonitor = touch " + marker + "\n");
        // bob's own commit is made without the hook (its fake uses a hooks-free commit), the entrypoint's git must be too.
        fakes.script("bob", "cat > /dev/null\ngit -C '" + jdk + "' -c core.hooksPath=/dev/null -c core.fsmonitor=false -c user.name=t -c user.email=t@t commit --quiet --allow-empty -m c\n");

        assertThat(run(Map.of()).exit()).isZero();

        assertThat(jobDir.resolve("result.bundle")).exists();
        assertThat(marker).doesNotExist();
    }
}
