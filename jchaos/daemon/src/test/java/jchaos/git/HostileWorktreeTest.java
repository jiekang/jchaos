package jchaos.git;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import jchaos.fakes.GitFixture;
import jchaos.git.IntakeRepository.Harvest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Acceptance: "the daemon never runs git in the worktree, and every git command it does run is immune to what
 * the agent planted" (architecture 9.1). An agent controls its worktree, its administrative directory below
 * {@code mirror.git/worktrees/<job_id>/}, and everything in {@code /job}. The tests plant the known ways to make git
 * run a program ({@code core.fsmonitor}, hooks, {@code diff.external}, {@code core.pager}, a redirected
 * {@code commondir} or {@code gitdir}, attribute drivers), check with a control that the plant does execute under an
 * ordinary {@code git} in the worktree, and then run every daemon-side git operation and check that no marker appears.
 */
class HostileWorktreeTest {

    private static final String JOB = GitFixture.JOB;

    @TempDir
    Path home;

    @TempDir
    Path outside;

    private GitFixture fixture;
    private Path worktree;
    private Path marker;
    private Path program;
    private DefaultProcessRunner runner;

    @BeforeEach
    void setUp() throws IOException {
        GitFixture.assumeGit();
        fixture = GitFixture.create(home);
        runner = new DefaultProcessRunner(Clock.systemUTC());
        worktree = fixture.addWorktree(JOB);
        marker = outside.resolve("EXECUTED");
        program = outside.resolve("evil.sh");
        Files.writeString(program, "#!/bin/sh\necho \"$0 $*\" >> '" + marker + "'\nexit 0\n");
        Files.setPosixFilePermissions(program, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    /** The agent replaces the worktree's {@code .git} link with a repository of its own, full of programs. */
    private void plantRepositoryInTheWorktree() throws IOException {
        Files.delete(worktree.resolve(".git"));
        GitFixture.git(worktree, "init", "--quiet");
        String evilConfig = """
                [core]
                \tfsmonitor = %1$s
                \tpager = %1$s
                \teditor = %1$s
                \tsshCommand = %1$s
                [diff]
                \texternal = %1$s
                [filter "evil"]
                \tclean = %1$s
                \tsmudge = %1$s
                [diff "evil"]
                \ttextconv = %1$s
                \tcommand = %1$s
                [credential]
                \thelper = %1$s
                """.formatted(program);
        Files.writeString(worktree.resolve(".git/config"), evilConfig, StandardOpenOption.APPEND);
        for (String hook : List.of("pre-commit", "post-checkout", "post-merge", "reference-transaction", "pre-push", "post-commit")) {
            Path file = worktree.resolve(".git/hooks").resolve(hook);
            Files.createDirectories(file.getParent());
            Files.copy(program, file, StandardCopyOption.REPLACE_EXISTING);
        }
        Files.writeString(worktree.resolve(".gitattributes"), "* filter=evil diff=evil\n");
    }

    /** The agent rewrites the files of its administrative directory inside the mirror. */
    private void plantTheAdministrativeDirectory() throws IOException {
        Path admin = fixture.mirror().resolve("worktrees").resolve(JOB);
        Path evilCommon = Files.createDirectories(worktree.resolve("evil-common"));
        GitFixture.git(evilCommon, "init", "--quiet", "--bare");
        Files.writeString(
                evilCommon.resolve("config"),
                "[core]\n\tbare = true\n\tfsmonitor = " + program + "\n\thooksPath = " + outside + "\n[diff]\n\texternal = "
                        + program + "\n");
        Files.writeString(admin.resolve("config.worktree"), "[core]\n\tfsmonitor = " + program + "\n\thooksPath = " + outside + "\n");
        Files.writeString(admin.resolve("commondir"), evilCommon + "\n");
        Files.writeString(admin.resolve("gitdir"), worktree.resolve(".git") + "\n");
        Files.writeString(admin.resolve("index"), "DIRC garbage that is not an index");
        Files.writeString(admin.resolve("HEAD"), "ref: refs/heads/evil\n");
        Path hooks = Files.createDirectories(admin.resolve("hooks"));
        Files.copy(program, hooks.resolve("reference-transaction"));
        Files.setPosixFilePermissions(hooks.resolve("reference-transaction"), PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private boolean executed() {
        return Files.exists(marker);
    }

    @Test
    void controlTheSamePlantsDoRunUnderAnOrdinaryGitInTheWorktree() throws IOException {
        plantRepositoryInTheWorktree();

        // What the daemon must never do: let git discover the repository in the worktree.
        GitFixture.git(worktree, "-c", "user.name=x", "-c", "user.email=x@example.com", "commit", "--quiet", "--allow-empty", "-m", "x");
        GitFixture.git(worktree, "status");

        assertThat(executed()).as("the plant is live: ordinary git in the worktree runs the agent's program").isTrue();
    }

    @Test
    void daemonSideGitNeverRunsWhatTheAgentPlanted() throws IOException {
        String head = fixture.commit(worktree, Map.of("src/Main.java", "class Main { int x; }\n"), "8000001: backport");
        Path bundle = fixture.bundle(worktree, JOB);
        plantRepositoryInTheWorktree();
        plantTheAdministrativeDirectory();
        // Also attack the job directory: a leftover next to the bundle.
        Files.writeString(fixture.jobDir(JOB).resolve("config"), "[core]\n\tfsmonitor = " + program + "\n");

        GitReader mirror = new GitReader(runner, GitCommand.forMirror(home));
        mirror.resolve("master");
        mirror.exists(fixture.baseSha());
        mirror.changedPaths(fixture.baseSha());
        mirror.addedLines(fixture.baseSha(), fixture.baseSha());
        mirror.showFile("master", "README.md");
        mirror.commitsBetween(Optional.empty(), "master");
        runner.runChecked(GitCommand.forMirror(home).spec("for-each-ref"));
        runner.runChecked(GitCommand.forMirror(home).spec("worktree", "list", "--porcelain"));
        runner.run(GitCommand.forMirror(home).spec("fsck", "--no-dangling", "--no-progress"));

        IntakeRepository intake = new IntakeRepository(runner, home, new MirrorLock());
        intake.create(JOB);
        Harvest harvest = intake.harvest(JOB, bundle, fixture.baseSha(), head, GitIdentity.DEFAULT, List.of("bob-key-value-1234"));
        assertThat(harvest).isInstanceOf(Harvest.Accepted.class);
        intake.fetchIntoMirror(JOB, head);

        // Deleting the worktree and pruning the administrative directory.
        SafeDelete.deleteTree(home, worktree);
        runner.runChecked(GitCommand.forMirror(home).spec("worktree", "prune"));
        intake.delete(JOB);

        assertThat(executed()).as("a program of the agent ran").isFalse();
        assertThat(fixture.mirror().resolve("worktrees").resolve(JOB)).as("pruned").doesNotExist();
        assertThat(worktree).doesNotExist();
        assertThat(GitFixture.git(home, "--git-dir=" + fixture.mirror(), "rev-parse", "refs/jchaos/intake/" + JOB).strip())
                .isEqualTo(head);
    }

    @Test
    void aWorktreeFullOfSymbolicLinksToTheStateIsDeletedAsLinksOnly() throws IOException {
        Path precious = Files.writeString(home.resolve("state.db"), "keep");
        Files.delete(worktree.resolve(".git"));
        Files.createSymbolicLink(worktree.resolve("state"), home);
        Files.createSymbolicLink(worktree.resolve("mirror"), fixture.mirror());

        SafeDelete.deleteTree(home, worktree);

        assertThat(worktree).doesNotExist();
        assertThat(precious).hasContent("keep");
        assertThat(fixture.mirror().resolve("HEAD")).exists();
    }

    @Test
    void aTreeWithADotGitEntryNeverReachesTheMirror() throws IOException {
        // A tree that contains ".git/hooks/post-checkout" would make a later checkout run a program. git add refuses to
        // build it, so the agent builds the objects with plumbing.
        String hook = GitFixture.git(worktree, "hash-object", "-w", program.toString()).strip();
        String hooks = GitFixture.gitWithInput(worktree, "100755 blob " + hook + "\tpost-checkout\n", "mktree").strip();
        String dotGit = GitFixture.gitWithInput(worktree, "040000 tree " + hooks + "\thooks\n", "mktree").strip();
        String baseTree = GitFixture.git(worktree, "ls-tree", fixture.baseSha());
        String tree = GitFixture.gitWithInput(worktree, baseTree + "040000 tree " + dotGit + "\t.git\n", "mktree").strip();
        String head = GitFixture.git(worktree, "commit-tree", tree, "-p", fixture.baseSha(), "-m", "evil").strip();
        GitFixture.git(worktree, "update-ref", "HEAD", head);
        Path bundle = fixture.bundle(worktree, JOB);

        IntakeRepository intake = new IntakeRepository(runner, home, new MirrorLock());
        intake.create(JOB);
        Harvest harvest = intake.harvest(JOB, bundle, fixture.baseSha(), head, GitIdentity.DEFAULT, List.of());

        assertThat(harvest).isInstanceOf(Harvest.Rejected.class);
        assertThat(((Harvest.Rejected) harvest).reason())
                .isIn(IntakeRepository.Reason.BUNDLE_CORRUPT, IntakeRepository.Reason.FORBIDDEN_PATH);
        assertThat(new GitReader(runner, GitCommand.forMirror(home)).resolve(IntakeRepository.mirrorRef(JOB))).isEmpty();
        assertThat(executed()).isFalse();
    }
}
