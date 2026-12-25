package jchaos.recovery;

import static jchaos.fakes.GitFixture.git;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import jchaos.config.JchaosConfig;
import jchaos.config.Secrets;
import jchaos.fakes.GitFixture;
import jchaos.fakes.MutableClock;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.fakes.TestConfig;
import jchaos.git.DefaultProcessRunner;
import jchaos.git.GitCommand;
import jchaos.git.GitMirrorManager;
import jchaos.git.IntakeRepository;
import jchaos.git.MirrorLock;
import jchaos.git.WorktreeBase;
import jchaos.result.JobInput;
import jchaos.supervisor.LaunchRequest;
import jchaos.supervisor.LaunchResult;
import jchaos.gate.CiTracker;
import jchaos.gate.MergeGate;
import jchaos.gate.train.MergeTrain;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.ops.AlertEngine;
import jchaos.pr.Janitor;
import jchaos.publish.LabelMirror;
import jchaos.publish.Publisher;
import jchaos.recovery.reconcile.GitHubReconciler;
import jchaos.release.ReleaseOrchestrator;
import jchaos.release.bump.VersionBumpService;
import jchaos.pr.ResultProcessor;
import jchaos.store.CandidatePatch;
import jchaos.store.Durability;
import jchaos.store.JobPatch;
import jchaos.store.NewCandidate;
import jchaos.store.NewJob;
import jchaos.store.SqliteStateStore;
import jchaos.supervisor.ContainerSupervisor;
import jchaos.supervisor.FakePodman;
import jchaos.watch.LedgerWatcher;
import jchaos.watch.prereq.PrerequisiteService;

/**
 * The daemon of the recovery tests, with real SQLite, a real mirror over local bare repositories (they stand for GitHub's git
 * side and for {@code openjdk/jdk}), a {@link FakePodman} and a {@link RecordingGitHubGateway}. {@link #restart()}
 * rebuilds every component over the same files, the same fake GitHub and the same fake Podman: a daemon that was killed
 * and started again, since the external world survives a crash and the process does not.
 */
public final class RecoveryWorld implements AutoCloseable {

    public static final Instant T0 = Instant.parse("2026-12-02T12:00:00Z");
    public static final String GITHUB_KEY = "ghp_0123456789abcdefghijklmnopqrstuvwxyz";
    public static final String BOB_KEY = "bob-key-value-1234567890";

    public final Path home;
    public final Path upstreamSource;
    public final Path upstream;
    public final Path origin;
    public final MutableClock clock = new MutableClock(T0);
    public final RecordingGitHubGateway gateway;
    public final FakePodman podman = new FakePodman(clock);
    public final String baseSha;

    public JchaosConfig config;
    public SqliteStateStore store;
    public GitMirrorManager mirror;
    public IntakeRepository intake;
    public ContainerSupervisor supervisor;
    public ResultProcessor resultProcessor;
    public Janitor janitor;
    public ReleaseOrchestrator releases;
    public VersionBumpService bumps;
    public GitHubReconciler reconciler;
    public RecoveryPass pass;
    public LedgerWatcher watcher;

    private final Map<String, String> overrides;
    private int jobSeq;

    public RecoveryWorld(Path tmp, Map<String, String> overrides) {
        this(tmp, overrides, new RecordingGitHubGateway());
    }

    /** A world over the given fake GitHub, for example one that fails on purpose (the kill-and-restart tests). */
    public RecoveryWorld(Path tmp, Map<String, String> overrides, RecordingGitHubGateway gateway) {
        GitFixture.assumeGit();
        this.overrides = overrides;
        this.gateway = gateway;
        try {
            home = Files.createDirectories(tmp.resolve("home"));
            upstreamSource = Files.createDirectories(tmp.resolve("upstream-src"));
            upstream = tmp.resolve("upstream.git");
            origin = tmp.resolve("origin.git");
            git(upstreamSource, "init", "--quiet", "--initial-branch=master");
            GitFixture.write(upstreamSource, "src/Main.java", "public class Main {}\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        git(upstreamSource, "add", "-A");
        GitFixture.run(upstreamSource, Map.of(), "commit", "--quiet", "-m", "8000000: initial base");
        baseSha = git(upstreamSource, "rev-parse", "HEAD").strip();
        git(tmp, "clone", "--quiet", "--bare", upstreamSource.toString(), upstream.toString());
        git(tmp, "clone", "--quiet", "--bare", upstreamSource.toString(), origin.toString());
        gateway.remoteBranchesMap.put("master", baseSha);
        build();
        mirror.ensureMirror();
        mirror.fetchOrigin();
        mirror.fetchUpstream();
    }

    /** A daemon that was killed and started again: new components over the same files and the same outside world. */
    public void restart() {
        store.close();
        build();
    }

    private void build() {
        Map<String, String> props = new java.util.HashMap<>(Map.of(
                "jchaos.mode", "production",
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master"));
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
        supervisor = new ContainerSupervisor(store, mirror, podman, intake, config, secrets, clock);
        PrerequisiteService prereq = new PrerequisiteService(mirror, config);
        resultProcessor = new ResultProcessor(store, gateway, mirror, intake, prereq, config, clock);
        janitor = new Janitor(store, gateway, config, clock, resultProcessor);
        AlertEngine alerts = new AlertEngine(gateway, store, config, clock);
        LabelMirror labelMirror = new LabelMirror(gateway);
        releases = new ReleaseOrchestrator(store, gateway, mirror, alerts, config, clock);
        bumps = new VersionBumpService(store, gateway, mirror, config, clock);
        reconciler = new GitHubReconciler(
                store, gateway, supervisor, resultProcessor, new Publisher(gateway, store, labelMirror), labelMirror,
                releases, bumps, alerts, config);
        pass = new RecoveryPass(store, mirror, supervisor, gateway, janitor, reconciler, config);
        MergeTrain train = new MergeTrain(
                store, gateway, mirror, new MergeGate(store, mirror), prereq, resultProcessor, config, clock);
        watcher = new LedgerWatcher(
                store,
                gateway,
                config,
                clock,
                prereq,
                new CiTracker(store, gateway, config, clock),
                resultProcessor,
                train,
                janitor,
                mirror,
                bumps,
                releases);
    }

    // ---- seeding

    /** A commit on {@code openjdk/jdk} master, fetched into the mirror: the upstream commit or an author's result. */
    public String commitUpstream(String message) {
        GitFixture.run(upstreamSource, Map.of(), "commit", "--allow-empty", "--quiet", "-m", message);
        String sha = git(upstreamSource, "rev-parse", "HEAD").strip();
        git(upstreamSource, "push", "--quiet", upstream.toString(), "master");
        mirror.fetchUpstream();
        return sha;
    }

    /**
     * What GitHub does when it squash-merges a PR: a new commit on master of {@code origin}, with the tree of
     * {@code headSha}. The mirror does not know it until its next fetch of {@code origin}.
     */
    public String squashMergeOnOrigin(String headSha, String title) {
        git(origin, "fetch", "--quiet", upstream.toString(), "+refs/heads/master:refs/jchaos-test/upstream");
        String tree = git(origin, "rev-parse", headSha + "^{tree}").strip();
        String parent = git(origin, "rev-parse", "refs/heads/master").strip();
        String sha = git(origin, "commit-tree", tree, "-p", parent, "-m", title).strip();
        git(origin, "update-ref", "refs/heads/master", sha);
        git(origin, "update-ref", "-d", "refs/jchaos-test/upstream");
        gateway.remoteBranchesMap.put("master", sha);
        return sha;
    }

    /** Inserts a candidate with the status and, optionally, an issue number. */
    public void candidate(String bugId, String title, String upstreamSha, CandidateStatus status, Integer issue) {
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, title, upstreamSha));
            CandidatePatch patch = CandidatePatch.create().setStatus(status);
            if (issue != null) {
                patch.setIssueNumber(issue);
            }
            w.updateCandidate(bugId, Optional.empty(), patch);
        });
    }

    /** The next job id (a valid ULID). */
    public String nextJobId() {
        return "01HZ0000000000000000000" + String.format("%03d", ++jobSeq);
    }

    /** Inserts a job and moves it to {@code state} (with a result for {@code SUCCEEDED}). */
    public String job(String bugId, JobKind kind, JobState state, String resultJson) {
        String id = nextJobId();
        store.run(Durability.NORMAL, w -> {
            w.insertJob(new NewJob(id, bugId, kind, "fp-" + id));
            if (state != JobState.QUEUED) {
                JobPatch running = JobPatch.to(JobState.RUNNING).setStartedAt(clock.instant());
                w.transitionJob(id, JobState.QUEUED, running);
            }
            if (state != JobState.QUEUED && state != JobState.RUNNING) {
                JobPatch end = JobPatch.to(state).setFinishedAt(clock.instant());
                if (resultJson != null) {
                    end.setResultJson(resultJson);
                }
                w.transitionJob(id, JobState.RUNNING, end);
            }
        });
        return id;
    }

    /** Queues an author job of {@code bugId} and launches it: the container runs {@link #podman}'s script. */
    public String launchAuthor(String bugId, String branch) {
        String id = nextJobId();
        store.run(Durability.NORMAL, w -> w.insertJob(new NewJob(id, bugId, JobKind.AUTHOR, "fp-" + id)));
        JobInput input = JobInput.of(id, JobKind.AUTHOR, bugId, 1, 2, 90, baseSha).withBranch(branch, baseSha);
        if (supervisor.launch(LaunchRequest.agent(input, new WorktreeBase.BaseTip())) != LaunchResult.STARTED) {
            throw new IllegalStateException("the job was not launched");
        }
        return id;
    }

    /** What the agent of a working author job does: a commit by jchaos, a bundle and a {@code READY} result. */
    public static FakePodman.Script authorCommits(String bugId) {
        return (spec, workspace, jobDir) -> {
            GitFixture.write(workspace, "src/Fix.java", "class Fix {}\n");
            Map<String, String> identity = Map.of(
                    "GIT_AUTHOR_NAME", "jchaos", "GIT_AUTHOR_EMAIL", "jchaos@users.noreply.github.com",
                    "GIT_COMMITTER_NAME", "jchaos", "GIT_COMMITTER_EMAIL", "jchaos@users.noreply.github.com");
            GitFixture.run(workspace, identity, "add", "-A");
            GitFixture.run(workspace, identity, "commit", "--quiet", "-m", bugId.substring(4) + ": fix");
            String head = git(workspace, "rev-parse", "HEAD").strip();
            String base = git(workspace, "rev-parse", "HEAD~1").strip();
            git(workspace, "bundle", "create", "--quiet", jobDir.resolve("result.bundle").toString(), base + "..HEAD");
            Files.writeString(jobDir.resolve("result.json"), authorReady(bugId, head));
            return FakePodman.Exit.exited(0);
        };
    }

    public static String authorReady(String bugId, String headSha) {
        return """
                {"schema":"jchaos.result.v1","kind":"author","bug_id":"%s","outcome":"READY","head_sha":"%s",
                 "summary":"Backported cleanly.","adaptations":[],"build":{"status":"pass"}}""".formatted(bugId, headSha);
    }

    @Override
    public void close() {
        store.close();
    }
}
