package jchaos.git;

import static jchaos.fakes.GitFixture.JOB;
import static jchaos.fakes.GitFixture.OTHER_JOB;
import static jchaos.fakes.GitFixture.git;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import jchaos.fakes.GitFixture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link GitMirrorManager} with real git; "origin" and "upstream" are local repositories. */
class GitMirrorManagerTest {

    @TempDir
    Path tmp;

    Path home;
    Path origin;
    Path upstream;
    GitMirrorManager manager;
    String originSha;
    String upstreamSha;

    @BeforeEach
    void setUp() throws IOException {
        GitFixture.assumeGit();
        home = tmp.resolve("home");
        Files.createDirectories(home);
        origin = remote("origin-src", "origin.git", "class Main {}\n");
        upstream = remote("upstream-src", "upstream.git", "class Up {}\n");
        originSha = git(origin, "rev-parse", "refs/heads/master").strip();
        upstreamSha = git(upstream, "rev-parse", "refs/heads/master").strip();
        manager = new GitMirrorManager(
                home,
                "master",
                new GitMirrorManager.Remote(origin.toString(), GitCommand.Protocol.FILE),
                new GitMirrorManager.Remote(upstream.toString(), GitCommand.Protocol.FILE),
                Optional::empty,
                new DefaultProcessRunner(Clock.systemUTC()),
                new MirrorLock(),
                Clock.fixed(Instant.ofEpochSecond(1_700_000_000L), ZoneOffset.UTC));
    }

    /** A bare repository (returned) with one commit on {@code master}, made from a scratch clone. */
    private Path remote(String work, String bare, String source) throws IOException {
        Path w = Files.createDirectories(tmp.resolve(work));
        git(w, "init", "--quiet", "--initial-branch=master");
        GitFixture.write(w, "src/Main.java", source);
        GitFixture.write(w, "script.sh", "#!/bin/sh\n");
        Files.setPosixFilePermissions(w.resolve("script.sh"), java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        git(w, "add", "-A");
        git(w, "commit", "--quiet", "-m", "8300001: first");
        Path b = tmp.resolve(bare);
        git(tmp, "clone", "--quiet", "--bare", w.toString(), b.toString());
        return b;
    }

    private void refresh() {
        manager.ensureMirror();
        manager.fetchOrigin();
        manager.fetchUpstream();
    }

    private String mirrorGit(String... args) {
        return git(GitCommand.mirrorPath(home), args);
    }

    @Test
    void ensureMirrorCreatesABareRepositoryAndIsIdempotent() {
        manager.ensureMirror();
        manager.ensureMirror();

        assertThat(mirrorGit("rev-parse", "--is-bare-repository").strip()).isEqualTo("true");
        assertThat(mirrorGit("config", "--get-all", "remote.origin.fetch"))
                .contains(GitMirrorManager.ORIGIN_HEADS)
                .contains(GitMirrorManager.ORIGIN_TAGS);
        assertThat(mirrorGit("config", "--get-all", "remote.upstream-jdk.fetch").strip())
                .isEqualTo(GitMirrorManager.UPSTREAM_REFSPEC);
        assertThat(mirrorGit("config", "remote.origin.url").strip()).isEqualTo(origin.toString());
    }

    @Test
    void fetchesLandInTheDocumentedRefLayout() {
        refresh();

        assertThat(manager.resolve("refs/remotes/origin/master")).contains(originSha);
        assertThat(manager.resolve(MirrorManager.UPSTREAM_MASTER)).contains(upstreamSha);
        assertThat(manager.originBase()).isEqualTo("refs/remotes/origin/master");
        // The mirror's own refs/heads namespace stays empty.
        assertThat(mirrorGit("for-each-ref", "refs/heads").strip()).isEmpty();
    }

    @Test
    void fetchOriginPrunesDeletedBranchesButKeepsTags() {
        git(origin, "branch", "backport", "master");
        git(origin, "tag", "jdk-1.0", "master");
        refresh();
        assertThat(manager.resolve("refs/remotes/origin/backport")).isPresent();

        git(origin, "branch", "-D", "backport");
        git(origin, "tag", "-d", "jdk-1.0");
        manager.fetchOrigin();

        assertThat(manager.resolve("refs/remotes/origin/backport")).isEmpty();
        assertThat(manager.resolve("refs/tags/jdk-1.0")).contains(originSha);
    }

    @Test
    void fetchOriginNeverOverwritesALocalTag() {
        refresh();
        manager.createAnnotatedTag("jdk-9", originSha, "release");
        String local = manager.resolve("refs/tags/jdk-9").orElseThrow();
        git(origin, "tag", "-f", "jdk-9", "master");

        assertThatThrownBy(manager::fetchOrigin).isInstanceOf(ProcessException.class);

        assertThat(manager.resolve("refs/tags/jdk-9")).contains(local);
    }

    @Test
    void upstreamFetchTakesOnlyMasterAndNoTags() {
        git(upstream, "branch", "pr/1", "master");
        git(upstream, "tag", "jdk-x", "master");
        refresh();

        assertThat(mirrorGit("for-each-ref", "refs/remotes/upstream-jdk").strip().lines().toList()).hasSize(1);
        assertThat(manager.resolve("refs/tags/jdk-x")).isEmpty();
    }

    @Test
    void createWorktreeAtTheBaseTipIsAReferenceCloneWithTwoMounts() throws IOException {
        refresh();

        Worktree worktree = manager.createWorktree(JOB, new WorktreeBase.BaseTip());

        Path workspace = home.resolve("worktrees").resolve(JOB);
        assertThat(worktree.path()).isEqualTo(workspace);
        assertThat(worktree.baseSha()).isEqualTo(originSha);
        assertThat(Files.readString(workspace.resolve("src/Main.java"))).isEqualTo("class Main {}\n");
        assertThat(Files.isExecutable(workspace.resolve("script.sh"))).isTrue();
        assertThat(git(workspace, "rev-parse", "HEAD").strip()).isEqualTo(originSha);
        Path objects = GitCommand.mirrorPath(home).resolve("objects");
        assertThat(Files.readString(workspace.resolve(".git/objects/info/alternates")).strip())
                .isEqualTo(objects.toString());
        assertThat(worktree.mounts()).containsExactly(
                new Mount(workspace, "/workspace/jdk", false), new Mount(objects, objects.toString(), true));
        // No agent-writable file lives in the mirror.
        assertThat(GitCommand.mirrorPath(home).resolve("worktrees")).doesNotExist();
    }

    @Test
    void theWorkspaceCanCommitAndBundleWithoutTouchingTheMirror() throws IOException {
        refresh();
        Path workspace = manager.createWorktree(JOB, new WorktreeBase.BaseTip()).path();
        String before = mirrorGit("count-objects", "-v");

        GitFixture.write(workspace, "src/New.java", "class New {}\n");
        git(workspace, "add", "-A");
        git(workspace, "commit", "--quiet", "-m", "8300002: change");
        String head = git(workspace, "rev-parse", "HEAD").strip();
        git(workspace, "bundle", "create", "--quiet", tmp.resolve("r.bundle").toString(), originSha + "..HEAD");

        assertThat(Files.size(tmp.resolve("r.bundle"))).isPositive();
        assertThat(mirrorGit("count-objects", "-v")).isEqualTo(before);
        assertThat(manager.exists(head)).isFalse();
    }

    @Test
    void createWorktreeOnABranchAndOnADetachedCommit() {
        git(origin, "branch", "pr-branch", "master");
        refresh();

        Worktree onBranch = manager.createWorktree(JOB, new WorktreeBase.Branch("pr-branch"));
        Worktree detached = manager.createWorktree(OTHER_JOB, new WorktreeBase.Detached(originSha));

        assertThat(onBranch.baseSha()).isEqualTo(originSha);
        assertThat(detached.baseSha()).isEqualTo(originSha);
        assertThat(manager.listWorktrees()).containsExactly(JOB, OTHER_JOB);
    }

    @Test
    void createWorktreeRejectsUnknownBasesAndBadInput() {
        refresh();

        assertThatThrownBy(() -> manager.createWorktree(JOB, new WorktreeBase.Branch("nope")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> manager.createWorktree(JOB, new WorktreeBase.Branch("--upload-pack=x")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> manager.createWorktree(JOB, new WorktreeBase.Detached("abc")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> manager.createWorktree("../x", new WorktreeBase.BaseTip()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(manager.listWorktrees()).isEmpty();
    }

    @Test
    void createWorktreeReplacesALeftoverAndRemoveIsIdempotent() throws IOException {
        refresh();
        Path workspace = manager.createWorktree(JOB, new WorktreeBase.BaseTip()).path();
        Files.writeString(workspace.resolve("leftover"), "x");

        manager.createWorktree(JOB, new WorktreeBase.BaseTip());
        assertThat(workspace.resolve("leftover")).doesNotExist();

        manager.removeWorktree(JOB);
        manager.removeWorktree(JOB);
        assertThat(workspace).doesNotExist();
        assertThat(manager.listWorktrees()).isEmpty();
    }

    @Test
    void checkCleanMergeTellsConflictsFromCleanMerges() {
        refresh();
        String tip = manager.resolve("refs/remotes/origin/master").orElseThrow();
        String clean = manager.createFileEditCommit(tip, Map.of("other.txt", "x\n"), "clean");
        String conflicting = manager.createFileEditCommit(tip, Map.of("src/Main.java", "class A {}\n"), "conflict");
        String moved = manager.createFileEditCommit(tip, Map.of("src/Main.java", "class B {}\n"), "moved");

        assertThat(manager.checkCleanMerge(clean, moved)).isTrue();
        assertThat(manager.checkCleanMerge(conflicting, moved)).isFalse();
        assertThatThrownBy(() -> manager.checkCleanMerge("0".repeat(40), moved)).isInstanceOf(ProcessException.class);
    }

    @Test
    void createEmptyCommitKeepsTheTreeAndIsMadeByTheDaemon() {
        refresh();

        String sha = manager.createEmptyCommit(originSha, "retrigger");

        assertThat(manager.isEmptyCommit(sha)).isTrue();
        assertThat(manager.parents(sha)).containsExactly(originSha);
        assertThat(manager.subject(sha)).contains("retrigger");
        assertThat(mirrorGit("log", "-1", "--format=%an <%ae>", sha).strip())
                .isEqualTo("jchaos <jchaos@users.noreply.github.com>");
    }

    @Test
    void createFileEditCommitChangesOnlyTheNamedFilesAndKeepsModes() {
        refresh();

        String sha = manager.createFileEditCommit(
                originSha, Map.of("script.sh", "#!/bin/sh\necho\n", "new/File.txt", "n\n"), "edit");

        assertThat(manager.changedPaths(sha)).containsExactlyInAnyOrder("script.sh", "new/File.txt");
        assertThat(mirrorGit("ls-tree", sha, "script.sh")).startsWith("100755 ");
        assertThat(mirrorGit("ls-tree", sha, "new/File.txt")).startsWith("100644 ");
        assertThat(manager.showFile(sha, "script.sh")).contains("#!/bin/sh\necho\n");
    }

    @Test
    void createFileEditCommitRejectsBadPathsAndLeavesNoScratchBehind() throws IOException {
        refresh();

        for (String bad : List.of("../x", "/etc/passwd", ".git/config", "a/../b", "a\tb", "")) {
            assertThatThrownBy(() -> manager.createFileEditCommit(originSha, Map.of(bad, "x"), "m"))
                    .as(bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> manager.createFileEditCommit(originSha, Map.of(), "m"))
                .isInstanceOf(IllegalArgumentException.class);
        manager.createFileEditCommit(originSha, Map.of("a.txt", "a"), "m");
        try (var entries = Files.list(home)) {
            assertThat(entries.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("edit-"))).isEmpty();
        }
    }

    @Test
    void createAnnotatedTagIsIdempotentForTheSameTarget() {
        refresh();

        manager.createAnnotatedTag("jdk-9+1", originSha, "tag message");
        manager.createAnnotatedTag("jdk-9+1", originSha, "tag message");

        assertThat(mirrorGit("cat-file", "-t", "refs/tags/jdk-9+1").strip()).isEqualTo("tag");
        String other = manager.createEmptyCommit(originSha, "other");
        assertThatThrownBy(() -> manager.createAnnotatedTag("jdk-9+1", other, "m"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> manager.createAnnotatedTag("-d", originSha, "m"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theDaemonCommitAndTheAnnotatedTagCarryTheIdentityOfTheProvider() {
        GitIdentity bot = GitIdentity.forBot("jchaos-app", 42L);
        GitMirrorManager botManager = new GitMirrorManager(
                home,
                "master",
                new GitMirrorManager.Remote(origin.toString(), GitCommand.Protocol.FILE),
                new GitMirrorManager.Remote(upstream.toString(), GitCommand.Protocol.FILE),
                Optional::empty,
                new DefaultProcessRunner(Clock.systemUTC()),
                new MirrorLock(),
                Clock.fixed(Instant.ofEpochSecond(1_700_000_000L), ZoneOffset.UTC),
                () -> bot);
        refresh();

        String commit = botManager.createEmptyCommit(originSha, "retrigger");
        botManager.createAnnotatedTag("jdk-9+2", originSha, "tag message");

        assertThat(mirrorGit("log", "-1", "--format=%an <%ae>|%cn <%ce>", commit).strip())
                .isEqualTo("jchaos-app[bot] <42+jchaos-app[bot]@users.noreply.github.com>"
                        + "|jchaos-app[bot] <42+jchaos-app[bot]@users.noreply.github.com>");
        assertThat(mirrorGit("for-each-ref", "--format=%(taggername) <%(taggeremail:trim)>", "refs/tags/jdk-9+2").strip())
                .isEqualTo("jchaos-app[bot] <42+jchaos-app[bot]@users.noreply.github.com>");
    }

    @Test
    void deleteLocalBranchIsIdempotent() {
        refresh();
        mirrorGit("update-ref", "refs/heads/jchaos-x", originSha);

        manager.deleteLocalBranch("jchaos-x");
        manager.deleteLocalBranch("jchaos-x");

        assertThat(manager.resolve("refs/heads/jchaos-x")).isEmpty();
        assertThatThrownBy(() -> manager.deleteLocalBranch("a..b")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void freeBytesIsPositive() {
        assertThat(manager.freeBytes()).isPositive();
    }

    @Test
    void repairRemovesStaleLocksAndLeavesAHealthyMirrorAlone() throws IOException {
        refresh();
        Files.writeString(GitCommand.mirrorPath(home).resolve("HEAD.lock"), "");
        Files.writeString(GitCommand.mirrorPath(home).resolve("refs/remotes/origin/master.lock"), "");

        RepairReport report = manager.repair();

        assertThat(report.staleLocksRemoved()).isEqualTo(2);
        assertThat(report.recloned()).isFalse();
        assertThat(report.fsckProblems()).isEmpty();
        assertThat(manager.resolve("refs/remotes/origin/master")).contains(originSha);
    }

    @Test
    void repairClonesACorruptMirrorAgain() throws IOException {
        refresh();
        try (var objects = Files.walk(GitCommand.mirrorPath(home).resolve("objects"))) {
            for (Path file : objects.filter(Files::isRegularFile).toList()) {
                if (file.getParent().getFileName().toString().length() == 2) {
                    Files.delete(file);
                }
            }
        }

        RepairReport report = manager.repair();

        assertThat(report.recloned()).isTrue();
        assertThat(report.fsckProblems()).isNotEmpty();
        assertThat(manager.resolve("refs/remotes/origin/master")).contains(originSha);
        assertThat(manager.exists(originSha)).isTrue();
        try (var entries = Files.list(home)) {
            assertThat(entries.map(p -> p.getFileName().toString())).anyMatch(n -> n.startsWith("mirror.git.corrupt-"));
        }
    }

    @Test
    void repairOfAMissingMirrorBuildsIt() {
        RepairReport report = manager.repair();

        assertThat(report.recloned()).isFalse();
        assertThat(manager.resolve("refs/remotes/origin/master")).contains(originSha);
    }
}
