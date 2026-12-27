package jchaos.git;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import jchaos.config.JchaosConfig;
import jchaos.config.PrivateFiles;
import jchaos.config.Secrets;
import jchaos.github.GitHubCredentials;
import jchaos.github.PatCredentials;
import jchaos.model.Ulid;

/**
 * The bare mirror and the job workspaces (architecture 9), on top of {@link GitCommand}, {@link GitReader} and
 * {@link ProcessRunner}.
 *
 * <p><b>Ref layout of {@code mirror.git}.</b> {@code origin} heads are fetched into {@code refs/remotes/origin/*} and its
 * tags into {@code refs/tags/*} (never pruned, so a release tag that is not yet pushed survives a fetch). The
 * {@code openjdk/jdk} {@code master} branch is fetched into {@link MirrorManager#UPSTREAM_MASTER}, without tags. The
 * {@code refs/heads/*} namespace is the daemon's own (see {@link #deleteLocalBranch}), and
 * {@code refs/jchaos/intake/<job_id>} holds the verified commits of a job ({@link IntakeRepository}).
 *
 * <p><b>Workspaces are reference clones, not git worktrees.</b> {@code worktrees/<job_id>/} is a repository of its own,
 * created with {@code git init} whose {@code objects/info/alternates} names {@code mirror.git/objects}, and checked
 * out detached at the base commit. The container gets the directory read-write and {@code mirror.git/objects}
 * read-only. A real worktree needs {@code mirror.git} itself inside the container and a writable object store, which
 * needs environment overrides that the agent could drop (architecture 9, the stated fallback). The consequence for the
 * trust boundary is that {@code mirror.git/worktrees/} never exists, so no agent-writable file lives in the mirror.
 *
 * <p>Mutating operations hold the {@link MirrorLock}. Every call has a timeout.
 */
@ApplicationScoped
public class GitMirrorManager implements MirrorManager {

    /** Where a remote is fetched from and over which transport. */
    public record Remote(String url, GitCommand.Protocol protocol) {}

    static final String ORIGIN = "origin";
    static final String UPSTREAM = "upstream-jdk";
    static final String ORIGIN_HEADS = "+refs/heads/*:refs/remotes/origin/*";
    static final String ORIGIN_TAGS = "refs/tags/*:refs/tags/*";
    /** Only {@code master}: the other branches of {@code openjdk/jdk} (thousands of {@code pr/*}) are never read. */
    static final String UPSTREAM_REFSPEC = "+refs/heads/master:" + UPSTREAM_MASTER;
    static final Duration FETCH_TIMEOUT = Duration.ofMinutes(30);

    private static final Pattern SHA = Pattern.compile("[0-9a-f]{40}");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/+-]*");

    private final Path home;
    private final String baseBranch;
    private final Remote origin;
    private final Remote upstream;
    private final Supplier<Optional<String>> token;
    private final ProcessRunner runner;
    private final MirrorLock lock;
    private final Clock clock;
    private final GitReader reader;
    private final Supplier<GitIdentity> identity;

    @Inject
    public GitMirrorManager(
            JchaosConfig config,
            ProcessRunner runner,
            MirrorLock lock,
            GitHubCredentials credentials,
            Clock clock,
            GitIdentityProvider identities) {
        this(
                config.home(),
                config.repo().baseBranch(),
                new Remote("https://github.com/" + config.repo().slug() + ".git", GitCommand.Protocol.HTTPS),
                new Remote("https://github.com/openjdk/jdk.git", GitCommand.Protocol.HTTPS),
                () -> Optional.ofNullable(credentials.token()).filter(k -> !k.isBlank()),
                runner,
                lock,
                clock,
                identities::identity);
    }

    public GitMirrorManager(JchaosConfig config, ProcessRunner runner, MirrorLock lock, Secrets secrets, Clock clock) {
        this(config, runner, lock, new PatCredentials(secrets), clock, new GitIdentityProvider(new PatCredentials(secrets)));
    }

    /** For tests, which fetch from local repositories and commit as {@link GitIdentity#DEFAULT}. Public so that tests of other packages build a real mirror. */
    public GitMirrorManager(
            Path home,
            String baseBranch,
            Remote origin,
            Remote upstream,
            Supplier<Optional<String>> token,
            ProcessRunner runner,
            MirrorLock lock,
            Clock clock) {
        this(home, baseBranch, origin, upstream, token, runner, lock, clock, () -> GitIdentity.DEFAULT);
    }

    /** For tests that commit as another identity. */
    public GitMirrorManager(
            Path home,
            String baseBranch,
            Remote origin,
            Remote upstream,
            Supplier<Optional<String>> token,
            ProcessRunner runner,
            MirrorLock lock,
            Clock clock,
            Supplier<GitIdentity> identity) {
        this.home = home.toAbsolutePath().normalize();
        this.baseBranch = baseBranch;
        this.origin = origin;
        this.upstream = upstream;
        this.token = token;
        this.runner = runner;
        this.lock = lock;
        this.clock = clock;
        this.identity = identity;
        this.reader = new GitReader(runner, GitCommand.forMirror(this.home));
    }

    private GitCommand mirror() {
        return GitCommand.forMirror(home);
    }

    private ProcessResult run(GitCommand command, String... args) {
        return runner.runChecked(command.spec(args));
    }

    // ---- mirror lifecycle

    @Override
    public void ensureMirror() {
        lock.run(() -> {
            Path mirrorDir = GitCommand.mirrorPath(home);
            try {
                if (!Files.isDirectory(mirrorDir)) {
                    PrivateFiles.createDirectories(home);
                    run(GitCommand.withoutRepository(home),
                            "init", "--bare", "--quiet", "--template=", "--initial-branch=" + baseBranch, mirrorDir.toString());
                }
            } catch (IOException e) {
                throw new UncheckedIOException("cannot create the mirror", e);
            }
            run(mirror(), "config", "remote.origin.url", origin.url());
            run(mirror(), "config", "--replace-all", "remote.origin.fetch", ORIGIN_HEADS);
            run(mirror(), "config", "--add", "remote.origin.fetch", ORIGIN_TAGS);
            run(mirror(), "config", "remote.upstream-jdk.url", upstream.url());
            run(mirror(), "config", "--replace-all", "remote.upstream-jdk.fetch", UPSTREAM_REFSPEC);
            run(mirror(), "config", "remote.upstream-jdk.tagOpt", "--no-tags");
        });
    }

    @Override
    public void fetchOrigin() {
        lock.run(() -> {
            GitCommand fetch = mirror().allowing(origin.protocol()).timeout(FETCH_TIMEOUT);
            if (origin.protocol() == GitCommand.Protocol.HTTPS) {
                Optional<String> key = token.get();
                if (key.isPresent()) {
                    fetch = fetch.withOriginToken(key.get());
                }
            }
            // Heads are pruned (a deleted backport branch disappears); tags are not, and are never overwritten: a tag
            // that origin moved away from the local one makes this fail, loudly, instead of rewriting a release tag.
            run(fetch, "fetch", "--quiet", "--no-tags", "--prune", "--no-write-fetch-head", ORIGIN, ORIGIN_HEADS);
            run(fetch, "fetch", "--quiet", "--no-tags", "--no-write-fetch-head", ORIGIN, ORIGIN_TAGS);
        });
    }

    @Override
    public void fetchUpstream() {
        lock.run(() -> run(
                mirror().allowing(upstream.protocol()).timeout(FETCH_TIMEOUT),
                "fetch", "--quiet", "--no-tags", "--no-write-fetch-head", UPSTREAM, UPSTREAM_REFSPEC));
    }

    @Override
    public RepairReport repair() {
        return lock.with(() -> {
            Path mirrorDir = GitCommand.mirrorPath(home);
            if (!Files.isDirectory(mirrorDir)) {
                refresh();
                return new RepairReport(0, false, List.of(), false);
            }
            int locks = removeStaleLocks(mirrorDir);
            run(mirror(), "worktree", "prune"); // workspaces are reference clones: this only tidies a mirror of an older layout
            ProcessResult fsck = runner.run(mirror().timeout(FETCH_TIMEOUT)
                    .spec("fsck", "--connectivity-only", "--no-dangling", "--no-progress"));
            List<String> problems = new ArrayList<>();
            for (String line : (fsck.stdout() + "\n" + fsck.stderr()).split("\n")) {
                if (!line.isBlank()) {
                    problems.add(line.strip());
                }
            }
            if (fsck.success()) {
                return new RepairReport(locks, true, problems, false);
            }
            moveAside(mirrorDir);
            refresh();
            return new RepairReport(locks, true, problems, true);
        });
    }

    private void refresh() {
        ensureMirror();
        fetchOrigin();
        fetchUpstream();
    }

    private void moveAside(Path mirrorDir) {
        try {
            Files.move(mirrorDir, home.resolve(GitCommand.MIRROR_DIR + ".corrupt-" + clock.instant().getEpochSecond()));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot move the corrupt mirror aside", e);
        }
    }

    /** Removes {@code *.lock} files below {@code mirror.git} (not below {@code objects}): no git of ours runs. */
    private static int removeStaleLocks(Path mirrorDir) {
        int[] removed = {0};
        try {
            Files.walkFileTree(mirrorDir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    return dir.equals(mirrorDir.resolve("objects")) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (attrs.isRegularFile() && file.getFileName().toString().endsWith(".lock")) {
                        Files.delete(file);
                        removed[0]++;
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("cannot remove stale locks", e);
        }
        return removed[0];
    }

    @Override
    public void gc() {
        lock.run(() -> {
            if (Files.isDirectory(GitCommand.mirrorPath(home))) {
                runner.runChecked(mirror().timeout(FETCH_TIMEOUT).spec("gc", "--quiet", "--prune=30.days.ago"));
            }
        });
    }

    @Override
    public long freeBytes() {
        try {
            return Files.getFileStore(home).getUsableSpace();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read the free space of " + home, e);
        }
    }

    // ---- reading

    @Override
    public String originBase() {
        return "refs/remotes/origin/" + baseBranch;
    }

    @Override
    public Optional<String> resolve(String ref) {
        return reader.resolve(ref);
    }

    @Override
    public boolean exists(String sha) {
        return reader.exists(sha);
    }

    @Override
    public boolean isAncestor(String ancestor, String descendant) {
        return reader.isAncestor(ancestor, descendant);
    }

    @Override
    public List<UpstreamCommit> commitsBetween(Optional<String> since, String until) {
        return reader.commitsBetween(since, until);
    }

    @Override
    public List<UpstreamCommit> commitsSince(Instant since, String until) {
        return reader.commitsSince(since, until);
    }

    @Override
    public Optional<UpstreamCommit> findUpstreamCommitByBug(String bugId) {
        return reader.findByBug(bugId, UPSTREAM_MASTER);
    }

    @Override
    public boolean bugOnBase(String bugId, String ref) {
        return reader.hasBug(bugId, ref);
    }

    @Override
    public Optional<String> showFile(String ref, String path) {
        return reader.showFile(ref, path);
    }

    @Override
    public List<String> changedPaths(String sha) {
        return reader.changedPaths(sha);
    }

    @Override
    public List<String> changedPaths(String base, String head) {
        return reader.changedPaths(base, head);
    }

    @Override
    public List<String> addedLines(String base, String head) {
        return reader.addedLines(base, head);
    }

    @Override
    public List<String> parents(String sha) {
        return reader.parents(sha);
    }

    @Override
    public boolean isEmptyCommit(String sha) {
        return reader.isEmptyCommit(sha);
    }

    @Override
    public Optional<String> subject(String sha) {
        return reader.subject(sha);
    }

    /**
     * G2 with {@code git merge-tree --write-tree}: the same merge as a scratch worktree would test, computed without a
     * checkout, so nothing is created that needs removing.
     */
    @Override
    public boolean checkCleanMerge(String headSha, String baseRef) {
        return lock.with(() -> {
            ProcessResult result = runner.run(mirror().spec(
                    "merge-tree", "--write-tree", "--no-messages",
                    GitCommand.requireArgument(baseRef), GitCommand.requireArgument(headSha)));
            // Exit 1 is "conflicts" (nothing on stderr with --no-messages); with a bad object it is also 1, but names it on stderr.
            if (result.timedOut() || (result.exitCode() != 0 && result.exitCode() != 1)
                    || (result.exitCode() == 1 && !result.stderr().isBlank())) {
                throw new ProcessException("git merge-tree failed with exit " + result.exitCode(), result);
            }
            return result.exitCode() == 0;
        });
    }

    // ---- creating objects

    @Override
    public String createEmptyCommit(String parentSha, String message) {
        return lock.with(() -> {
            String tree = treeOf(parentSha);
            return commitTree(tree, parentSha, message);
        });
    }

    @Override
    public String createFileEditCommit(String parentSha, Map<String, String> newContents, String message) {
        if (newContents.isEmpty()) {
            throw new IllegalArgumentException("no file to edit");
        }
        newContents.keySet().forEach(GitMirrorManager::requireRepositoryPath);
        return lock.with(() -> {
            Path scratch = null;
            try {
                scratch = Files.createTempDirectory(scratchParent(), "edit-");
                GitCommand indexed = mirror().withEnv("GIT_INDEX_FILE", scratch.resolve("index").toString());
                run(indexed, "read-tree", GitCommand.requireArgument(parentSha));
                StringBuilder entries = new StringBuilder();
                for (Map.Entry<String, String> file : newContents.entrySet()) {
                    String blob = runner.runChecked(mirror().spec("hash-object", "-w", "--stdin").withStdin(file.getValue()))
                            .stdout().strip();
                    entries.append(modeOf(parentSha, file.getKey())).append(' ').append(blob).append('\t')
                            .append(file.getKey()).append('\n');
                }
                runner.runChecked(indexed.spec("update-index", "--index-info").withStdin(entries.toString()));
                String tree = runner.runChecked(indexed.spec("write-tree")).stdout().strip();
                return commitTree(tree, parentSha, message);
            } catch (IOException e) {
                throw new UncheckedIOException("cannot create the commit", e);
            } finally {
                if (scratch != null) {
                    try {
                        SafeDelete.deleteTree(home, scratch);
                    } catch (IOException e) {
                        // A scratch directory left behind holds only a copy of public tree data.
                    }
                }
            }
        });
    }

    private Path scratchParent() throws IOException {
        PrivateFiles.createDirectories(home);
        return home;
    }

    /** The mode of {@code path} in {@code parentSha}, or {@code 100644} for a new file. */
    private String modeOf(String parentSha, String path) {
        ProcessResult listing = runner.runChecked(mirror().spec("ls-tree", GitCommand.requireArgument(parentSha), "--", path));
        String line = listing.stdout().strip();
        if (line.isEmpty()) {
            return "100644";
        }
        String[] fields = line.split("[ \t]", 4);
        if (!fields[1].equals("blob") || fields[0].equals("120000")) {
            throw new IllegalArgumentException("not a regular file in the parent: " + path);
        }
        return fields[0];
    }

    private String treeOf(String sha) {
        return runner.runChecked(mirror().spec("rev-parse", "--verify", "--end-of-options", GitCommand.requireArgument(sha) + "^{tree}"))
                .stdout()
                .strip();
    }

    private String commitTree(String tree, String parentSha, String message) {
        return runner.runChecked(mirror().asDaemon(identity.get())
                        .spec("commit-tree", "-p", GitCommand.requireArgument(parentSha), "-F", "-", tree)
                        .withStdin(message.endsWith("\n") ? message : message + "\n"))
                .stdout()
                .strip();
    }

    @Override
    public void createAnnotatedTag(String name, String targetSha, String message) {
        requireName(name);
        GitIdentity tagger = identity.get();
        lock.run(() -> {
            String ref = "refs/tags/" + name;
            Optional<String> existing = reader.resolve(ref);
            if (existing.isPresent()) {
                if (existing.get().equals(reader.resolve(targetSha).orElse(null))) {
                    return; // already created (a replay of the intent)
                }
                throw new IllegalStateException("tag " + name + " exists and points elsewhere");
            }
            runner.runChecked(mirror().asDaemon(tagger)
                    .spec("tag", "-a", "-F", "-", name, GitCommand.requireArgument(targetSha))
                    .withStdin(message.endsWith("\n") ? message : message + "\n"));
        });
    }

    @Override
    public void deleteLocalBranch(String name) {
        requireName(name);
        lock.run(() -> run(mirror(), "update-ref", "-d", "refs/heads/" + name));
    }

    // ---- workspaces

    @Override
    public Worktree createWorktree(String jobId, WorktreeBase base) {
        Path workspace = workspacePath(jobId);
        fetchOrigin();
        String sha = baseCommit(base);
        Path objects = GitCommand.mirrorPath(home).resolve("objects");
        try {
            SafeDelete.deleteTree(home, workspace);
            PrivateFiles.createDirectories(workspace);
            run(GitCommand.withoutRepository(home), "init", "--quiet", "--template=", workspace.toString());
            Files.writeString(workspace.resolve(".git").resolve("objects").resolve("info").resolve("alternates"), objects + "\n");
            run(GitCommand.forFreshWorkspace(home, jobId), "checkout", "--quiet", "--detach", "--force", sha);
        } catch (IOException | RuntimeException e) {
            try {
                SafeDelete.deleteTree(home, workspace);
            } catch (IOException cleanup) {
                e.addSuppressed(cleanup);
            }
            if (e instanceof IOException io) {
                throw new UncheckedIOException("cannot create the workspace", io);
            }
            throw (RuntimeException) e;
        }
        return new Worktree(jobId, workspace, sha, List.of(
                new Mount(workspace, "/workspace/jdk", false),
                new Mount(objects, objects.toString(), true)));
    }

    private String baseCommit(WorktreeBase base) {
        Optional<String> sha = switch (base) {
            case WorktreeBase.BaseTip tip -> reader.resolve(originBase());
            case WorktreeBase.Branch branch -> {
                requireName(branch.name());
                yield reader.resolve("refs/remotes/origin/" + branch.name());
            }
            case WorktreeBase.Detached detached -> {
                if (!SHA.matcher(detached.sha()).matches()) {
                    throw new IllegalArgumentException("not a full commit id");
                }
                yield reader.resolve(detached.sha());
            }
        };
        return sha.orElseThrow(() -> new IllegalStateException("the base of the workspace does not exist in the mirror"));
    }

    @Override
    public void removeWorktree(String jobId) {
        try {
            SafeDelete.deleteTree(home, workspacePath(jobId));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot delete the workspace", e);
        }
    }

    @Override
    public List<String> listWorktrees() {
        Path dir = home.resolve(GitCommand.WORKTREES_DIR);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        List<String> ids = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            for (Path entry : entries) {
                if (Ulid.isValid(entry.getFileName().toString())) {
                    ids.add(entry.getFileName().toString());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot list the workspaces", e);
        }
        return ids.stream().sorted().toList();
    }

    private Path workspacePath(String jobId) {
        if (!Ulid.isValid(jobId)) {
            throw new IllegalArgumentException("not a job id");
        }
        return home.resolve(GitCommand.WORKTREES_DIR).resolve(jobId);
    }

    // ---- validation

    private static void requireName(String name) {
        if (name == null || !NAME.matcher(name).matches() || name.contains("..") || name.contains("//")
                || name.endsWith("/") || name.endsWith(".") || name.endsWith(".lock")) {
            throw new IllegalArgumentException("not a valid ref name");
        }
    }

    /** A path inside the repository: relative, no {@code .} or {@code ..}, no {@code .git}, no tab or newline. */
    static void requireRepositoryPath(String path) {
        IntakeRepository.forbiddenChange(new GitReader.ChangedEntry("M", "100644", "100644", path))
                .ifPresent(why -> {
                    throw new IllegalArgumentException("not a repository path: " + why);
                });
        if (path.indexOf('\t') >= 0 || path.indexOf('\n') >= 0 || path.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("not a repository path");
        }
    }
}
