package jchaos.fakes;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * A real {@code git} for the tests that must run it (the hostile-worktree tests and the intake repository tests of
 * phase 2). It builds {@code $JCHAOS_HOME} the way the daemon will: a bare {@code mirror.git} that holds one commit on
 * {@code master}, and agent worktrees of it. The helper plays the <em>agent</em> and the operator: it runs plain git
 * (not the daemon's hardened {@code GitCommand}), exactly as a container would.
 *
 * <p>Tests that use it call {@link #assumeGit()} first, so that they are skipped, with a message, when git is missing.
 */
public final class GitFixture {

    /** A valid job id (a ULID) for the tests. */
    public static final String JOB = "01HZ0000000000000000000001";

    public static final String OTHER_JOB = "01HZ0000000000000000000002";

    private final Path home;
    private final String baseSha;

    private GitFixture(Path home, String baseSha) {
        this.home = home;
        this.baseSha = baseSha;
    }

    /** Skips the calling test when {@code git} cannot be run. */
    public static void assumeGit() {
        org.junit.jupiter.api.Assumptions.assumeTrue(gitAvailable(), "git is not installed: test skipped");
    }

    private static boolean gitAvailable() {
        try {
            Process process = new ProcessBuilder("git", "--version").redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            return process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    /** Creates {@code home/mirror.git} with one commit on {@code master}: a small tree of source files. */
    public static GitFixture create(Path home) {
        try {
            Path source = Files.createDirectories(home.resolve("source"));
            run(source, Map.of(), "init", "--quiet", "--initial-branch=master");
            write(source, "src/Main.java", "class Main {}\n");
            write(source, "make/autoconf/version-numbers", "DEFAULT_VERSION_UPDATE=33\n");
            write(source, "README.md", "readme\n");
            run(source, Map.of(), "add", "-A");
            run(source, Map.of(), "commit", "--quiet", "-m", "base");
            String sha = run(source, Map.of(), "rev-parse", "HEAD").strip();
            run(home, Map.of(), "clone", "--quiet", "--bare", source.toString(), home.resolve("mirror.git").toString());
            Files.createDirectories(home.resolve("worktrees"));
            Files.createDirectories(home.resolve("jobs"));
            return new GitFixture(home, sha);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public Path home() {
        return home;
    }

    public Path mirror() {
        return home.resolve("mirror.git");
    }

    /** The commit that {@code master} of the mirror points to. */
    public String baseSha() {
        return baseSha;
    }

    public Path worktree(String jobId) {
        return home.resolve("worktrees").resolve(jobId);
    }

    public Path jobDir(String jobId) {
        return home.resolve("jobs").resolve(jobId);
    }

    /** Creates {@code worktrees/<job_id>} detached at the base commit, like the daemon does. */
    public Path addWorktree(String jobId) {
        run(home, Map.of(), "--git-dir=" + mirror(), "worktree", "add", "--quiet", "--detach", worktree(jobId).toString(), baseSha);
        return worktree(jobId);
    }

    /** Moves {@code master} of the mirror, like a fetch from upstream would. */
    public void setMaster(String sha) {
        run(home, Map.of(), "--git-dir=" + mirror(), "update-ref", "refs/heads/master", sha);
    }

    /** What the agent does: write the files, commit as {@code jchaos}, and return the new head. */
    public String commit(Path worktree, Map<String, String> files, String message) {
        return commitAs(worktree, files, message, "jchaos", "jchaos@users.noreply.github.com");
    }

    public String commitAs(Path worktree, Map<String, String> files, String message, String name, String email) {
        try {
            for (Map.Entry<String, String> file : files.entrySet()) {
                write(worktree, file.getKey(), file.getValue());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Map<String, String> identity = Map.of(
                "GIT_AUTHOR_NAME", name,
                "GIT_AUTHOR_EMAIL", email,
                "GIT_COMMITTER_NAME", name,
                "GIT_COMMITTER_EMAIL", email);
        run(worktree, identity, "add", "-A");
        run(worktree, identity, "commit", "--quiet", "--allow-empty", "-m", message);
        return run(worktree, Map.of(), "rev-parse", "HEAD").strip();
    }

    /** What the entrypoint does: {@code git bundle create /workspace/job/result.bundle <base>..HEAD}. */
    public Path bundle(Path worktree, String jobId) {
        try {
            Files.createDirectories(jobDir(jobId));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Path bundle = jobDir(jobId).resolve("result.bundle");
        run(worktree, Map.of(), "bundle", "create", "--quiet", bundle.toString(), baseSha + "..HEAD");
        return bundle;
    }

    /** Runs plain git in {@code dir} and returns its standard output. Throws on a non-zero exit. */
    public static String git(Path dir, String... args) {
        return run(dir, Map.of(), args);
    }

    /** Runs plain git with {@code input} on its standard input and returns its standard output. */
    public static String gitWithInput(Path dir, String input, String... args) {
        return execute(dir, Map.of(), input, args);
    }

    public static String run(Path dir, Map<String, String> env, String... args) {
        return execute(dir, env, null, args);
    }

    private static String execute(Path dir, Map<String, String> env, String input, String... args) {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).directory(dir.toFile());
        builder.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        builder.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        builder.environment().put("GIT_AUTHOR_NAME", "jchaos");
        builder.environment().put("GIT_AUTHOR_EMAIL", "jchaos@users.noreply.github.com");
        builder.environment().put("GIT_COMMITTER_NAME", "jchaos");
        builder.environment().put("GIT_COMMITTER_EMAIL", "jchaos@users.noreply.github.com");
        builder.environment().putAll(env);
        try {
            Process process = builder.start();
            if (input != null) {
                process.getOutputStream().write(input.getBytes(StandardCharsets.UTF_8));
            }
            process.getOutputStream().close();
            byte[] out = process.getInputStream().readAllBytes();
            byte[] err = process.getErrorStream().readAllBytes();
            if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IllegalStateException(
                        "git " + String.join(" ", args) + " failed: " + new String(err, StandardCharsets.UTF_8));
            }
            return new String(out, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Writes {@code content} to {@code relative} below {@code dir}, creating the directories. */
    public static void write(Path dir, String relative, String content) throws IOException {
        Path file = dir.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}
