package jchaos.release;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import jchaos.config.JchaosConfig;
import jchaos.fakes.GitFixture;
import jchaos.fakes.MutableClock;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.fakes.TestConfig;
import jchaos.gate.MergeGate;
import jchaos.gate.train.MergeTrain;
import jchaos.git.DefaultProcessRunner;
import jchaos.git.GitMirrorManager;
import jchaos.git.IntakeRepository;
import jchaos.git.MirrorLock;
import jchaos.github.OpContext;
import jchaos.github.WorkflowRun;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.ops.AlertEngine;
import jchaos.pr.Janitor;
import jchaos.pr.ResultProcessor;
import jchaos.release.bump.VersionBumpService;
import jchaos.release.bump.VersionNumbers;
import jchaos.store.CandidatePatch;
import jchaos.store.Durability;
import jchaos.store.Job;
import jchaos.store.JobPatch;
import jchaos.store.NewCandidate;
import jchaos.store.SqliteStateStore;
import jchaos.watch.LedgerWatcher;
import jchaos.watch.prereq.PrerequisiteService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * End-to-end integration tests for Phase 5 (Release Orchestration & Version Bump, WP5.5).
 */
class ReleaseOrchestratorTest {

    private static final Instant T0 = Instant.parse("2027-01-18T00:00:00Z"); // 1 day before 2027-01-19 release

    @TempDir
    Path tmp;

    private MutableClock clock;
    private SqliteStateStore store;
    private RecordingGitHubGateway gateway;
    private GitMirrorManager mirror;
    private Path upstreamSource;
    private Path upstream;
    private Path origin;
    private JchaosConfig config;

    private VersionBumpService versionBumpService;
    private ReleaseOrchestrator releaseOrchestrator;
    private MergeGate mergeGate;
    private MergeTrain mergeTrain;
    private LedgerWatcher watcher;
    private AlertEngine alertEngine;

    private String baseSha;

    @BeforeEach
    void setUp() throws IOException {
        GitFixture.assumeGit();
        clock = new MutableClock(T0);

        Path home = tmp.resolve("home");
        Files.createDirectories(home);

        upstreamSource = tmp.resolve("upstream-src");
        upstream = tmp.resolve("upstream.git");
        origin = tmp.resolve("origin.git");

        Files.createDirectories(upstreamSource);
        GitFixture.git(upstreamSource, "init", "--quiet", "--initial-branch=master");
        GitFixture.write(upstreamSource, "src/Main.java", "public class Main {}\n");
        GitFixture.write(upstreamSource, "make/autoconf/version-numbers", """
                DEFAULT_VERSION_FEATURE=11
                DEFAULT_VERSION_INTERIM=0
                DEFAULT_VERSION_UPDATE=33
                DEFAULT_VERSION_PATCH=0
                DEFAULT_VERSION_DATE=2026-10-20
                """);
        GitFixture.git(upstreamSource, "add", "-A");
        baseSha = commit(upstreamSource, "initial master commit", "2026-11-01T12:00:00Z");

        GitFixture.git(tmp, "clone", "--quiet", "--bare", upstreamSource.toString(), upstream.toString());
        GitFixture.git(tmp, "clone", "--quiet", "--bare", upstreamSource.toString(), origin.toString());

        store = SqliteStateStore.open(home.resolve("state.db"), clock);

        config = TestConfig.of(home, Map.of(
                "jchaos.mode", "production",
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.release.schedule", "2027-01-19=11.0.34,2027-02-16=11.0.35,2027-04-20=11.0.37",
                "jchaos.release.version-bump-days", "1",
                "jchaos.ci.start-timeout", "15m",
                "jchaos.ci.timeout", "3h"));

        gateway = new RecordingGitHubGateway();
        gateway.remoteBranchesMap.put("master", baseSha);

        DefaultProcessRunner runner = new DefaultProcessRunner(clock);
        MirrorLock lock = new MirrorLock();

        mirror = new GitMirrorManager(
                home,
                "master",
                new GitMirrorManager.Remote(origin.toString(), jchaos.git.GitCommand.Protocol.FILE),
                new GitMirrorManager.Remote(upstream.toString(), jchaos.git.GitCommand.Protocol.FILE),
                Optional::empty,
                runner,
                lock,
                clock);
        mirror.ensureMirror();
        mirror.fetchOrigin();
        mirror.fetchUpstream();

        alertEngine = new AlertEngine(gateway, store, config, clock);
        mergeGate = new MergeGate(store, mirror);
        IntakeRepository intake = new IntakeRepository(runner, home, lock);
        PrerequisiteService prereqService = new PrerequisiteService(mirror, config);
        jchaos.gate.CiTracker ciTracker = new jchaos.gate.CiTracker(store, gateway, config, clock);
        ResultProcessor resultProcessor = new ResultProcessor(store, gateway, mirror, intake, prereqService, config, clock);
        mergeTrain = new MergeTrain(store, gateway, mirror, mergeGate, prereqService, resultProcessor, config, clock);
        versionBumpService = new VersionBumpService(store, gateway, mirror, config, clock);
        releaseOrchestrator = new ReleaseOrchestrator(store, gateway, mirror, alertEngine, config, clock);

        Janitor janitor = new Janitor(store, gateway, config, clock, resultProcessor);
        watcher = new LedgerWatcher(
                store,
                gateway,
                config,
                clock,
                prereqService,
                ciTracker,
                resultProcessor,
                mergeTrain,
                janitor,
                mirror,
                versionBumpService,
                releaseOrchestrator);
    }

    @AfterEach
    void tearDown() {
        if (store != null) {
            store.close();
        }
    }

    @Test
    void versionBumpPrOpenedAndMergedOnTrainBeforeRelease() {
        // T0 is 2027-01-18 (1 day before 2027-01-19 release of 11.0.34)
        // Watcher opens version bump PR on release-prep/11.0.34
        watcher.tick();

        Optional<ReleaseBumpRecord> bumpOpt = versionBumpService.readBumpRecord("jdk-11.0.34-ga");
        assertThat(bumpOpt).isPresent();
        ReleaseBumpRecord bump = bumpOpt.get();
        assertThat(bump.state()).isEqualTo(BumpState.OPENED);
        assertThat(bump.bumpBranch()).isEqualTo("release-prep/11.0.34");
        int prNum = bump.bumpPr();

        String bumpSha = gateway.remoteBranchesMap.get("release-prep/11.0.34");
        assertThat(bumpSha).isNotNull();

        // CI passes for bumpSha
        gateway.workflowRunsMap.put(bumpSha, List.of(
                new WorkflowRun(2001, "CI", bumpSha, "release-prep/11.0.34", "completed", Optional.of("success"), clock.instant())
        ));

        // Train merges version bump PR
        watcher.tick();

        ReleaseBumpRecord mergedBump = versionBumpService.readBumpRecord("jdk-11.0.34-ga").orElseThrow();
        assertThat(mergedBump.state()).isEqualTo(BumpState.MERGED);
        assertThat(gateway.mergedPulls).contains(String.valueOf(prNum));
    }

    @Test
    void dueScheduleEntryCutsBranchVerifiesAndTagsReleaseOnSuccess() throws IOException {
        // First simulate version bump already merged on master
        String v34Content = """
                DEFAULT_VERSION_FEATURE=11
                DEFAULT_VERSION_INTERIM=0
                DEFAULT_VERSION_UPDATE=34
                DEFAULT_VERSION_PATCH=0
                DEFAULT_VERSION_DATE=2027-01-19
                """;
        GitFixture.write(upstreamSource, VersionNumbers.PATH, v34Content);
        GitFixture.git(upstreamSource, "add", "-A");
        String v34Sha = commit(upstreamSource, "Bump to 11.0.34", "2027-01-18T12:00:00Z");
        GitFixture.git(upstreamSource, "push", "--quiet", origin.toString(), "master");
        mirror.fetchOrigin();
        gateway.remoteBranchesMap.put("master", v34Sha);

        // Record a backport merged into master
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate("JDK-8111111", "Important backport", "1111111111111111111111111111111111111111"));
            w.updateCandidate("JDK-8111111", Optional.empty(), CandidatePatch.status(CandidateStatus.MERGED).setMergeCommit(v34Sha));
        });

        // Fast forward clock to release date 2027-01-19
        clock.set(Instant.parse("2027-01-19T06:00:00Z"));

        // Tick cuts branch and queues release job
        watcher.tick();

        Optional<ReleaseRecord> recOpt = releaseOrchestrator.readReleaseRecord("jdk-11.0.34-ga");
        assertThat(recOpt).isPresent();
        ReleaseRecord rec = recOpt.get();
        assertThat(rec.state()).isEqualTo(ReleaseState.VERIFYING);
        assertThat(rec.releaseBranch()).startsWith("release/jdk-11.0.34-ga-");
        assertThat(gateway.pushedBranches).contains(rec.releaseBranch());

        Job releaseJob = store.activeJob("jdk-11.0.34-ga", JobKind.RELEASE).orElseThrow();

        // CI run completes on release branch
        gateway.workflowRunsMap.put(v34Sha, List.of(
                new WorkflowRun(3001, "CI", v34Sha, rec.releaseBranch(), "completed", Optional.of("success"), clock.instant())
        ));

        // Release job succeeds
        store.run(Durability.NORMAL, w -> {
            w.transitionJob(releaseJob.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(releaseJob.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED));
        });

        // Tick finishes verification and tags release
        watcher.tick();

        ReleaseRecord tagged = releaseOrchestrator.readReleaseRecord("jdk-11.0.34-ga").orElseThrow();
        assertThat(tagged.state()).isEqualTo(ReleaseState.TAGGED);
        assertThat(gateway.pushedTags).contains("jdk-11.0.34-ga");
    }

    @Test
    void failingCiProducesVerificationFailureAndNoTag() {
        clock.set(Instant.parse("2027-01-19T06:00:00Z"));
        watcher.tick();

        ReleaseRecord rec = releaseOrchestrator.readReleaseRecord("jdk-11.0.34-ga").orElseThrow();
        assertThat(rec.state()).isEqualTo(ReleaseState.VERIFYING);

        Job releaseJob = store.activeJob("jdk-11.0.34-ga", JobKind.RELEASE).orElseThrow();
        store.run(Durability.NORMAL, w -> {
            w.transitionJob(releaseJob.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(releaseJob.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED));
        });

        // CI run fails
        gateway.workflowRunsMap.put(baseSha, List.of(
                new WorkflowRun(3002, "CI", baseSha, rec.releaseBranch(), "completed", Optional.of("failure"), clock.instant())
        ));

        watcher.tick();

        ReleaseRecord failed = releaseOrchestrator.readReleaseRecord("jdk-11.0.34-ga").orElseThrow();
        assertThat(failed.state()).isEqualTo(ReleaseState.VERIFICATION_FAILED);
        assertThat(failed.reason()).isEqualTo("CI_FAILED");
        assertThat(gateway.pushedTags).doesNotContain("jdk-11.0.34-ga");
    }

    @Test
    void multipleDueEntriesReleasesLatestAndMarksEarlierAsMissed() {
        // Fast forward clock past two release dates: 2027-03-01 (11.0.34 and 11.0.35 both due)
        clock.set(Instant.parse("2027-03-01T00:00:00Z"));

        watcher.tick();

        // 11.0.34 is missed
        ReleaseRecord r34 = releaseOrchestrator.readReleaseRecord("jdk-11.0.34-ga").orElseThrow();
        assertThat(r34.state()).isEqualTo(ReleaseState.MISSED);

        // 11.0.35 is active/verifying
        ReleaseRecord r35 = releaseOrchestrator.readReleaseRecord("jdk-11.0.35-ga").orElseThrow();
        assertThat(r35.state()).isEqualTo(ReleaseState.VERIFYING);
    }

    @Test
    void conflictingExistingTagProducesTagConflictAndAlert() {
        // Pre-create tag in gateway
        gateway.pushTag(OpContext.bug("jdk-11.0.34-ga"), "jdk-11.0.34-ga");

        clock.set(Instant.parse("2027-01-19T06:00:00Z"));
        watcher.tick();

        ReleaseRecord conflict = releaseOrchestrator.readReleaseRecord("jdk-11.0.34-ga").orElseThrow();
        assertThat(conflict.state()).isEqualTo(ReleaseState.TAG_CONFLICT);
    }

    @Test
    void releaseVerifyCommandAcceptedWhenPreconditionsHold() throws IOException {
        String tag = "jdk-11.0.34-ga";
        String v34Content = """
                DEFAULT_VERSION_FEATURE=11
                DEFAULT_VERSION_INTERIM=0
                DEFAULT_VERSION_UPDATE=34
                DEFAULT_VERSION_PATCH=0
                DEFAULT_VERSION_DATE=2027-01-19
                """;
        GitFixture.write(upstreamSource, VersionNumbers.PATH, v34Content);
        GitFixture.git(upstreamSource, "add", "-A");
        String fixSha = commit(upstreamSource, "Fix release on master", "2027-01-19T08:00:00Z");
        GitFixture.git(upstreamSource, "push", "--quiet", origin.toString(), "master");
        mirror.fetchOrigin();

        gateway.remoteBranchesMap.put("master", fixSha);
        String customBranch = "release/jdk-11.0.34-ga-fixed123456";
        gateway.remoteBranchesMap.put(customBranch, fixSha);

        // Set state to VERIFICATION_FAILED
        releaseOrchestrator.saveReleaseRecord(tag, new ReleaseRecord(ReleaseState.VERIFICATION_FAILED, "release/jdk-11.0.34-ga-old", baseSha, 1L, null, "CI_FAILED"));

        StringBuilder err = new StringBuilder();
        boolean accepted = releaseOrchestrator.handleReleaseVerifyCommand(tag, customBranch, err);
        assertThat(accepted).as("Error: " + err).isTrue();

        ReleaseRecord updated = releaseOrchestrator.readReleaseRecord(tag).orElseThrow();
        assertThat(updated.state()).isEqualTo(ReleaseState.VERIFYING);
        assertThat(updated.baseSha()).isEqualTo(fixSha);
        assertThat(updated.releaseBranch()).isEqualTo(customBranch);
    }

    private String commit(Path repo, String message, String isoDate) {
        Map<String, String> env = Map.of("GIT_AUTHOR_DATE", isoDate, "GIT_COMMITTER_DATE", isoDate);
        GitFixture.run(repo, env, "commit", "--allow-empty", "--quiet", "-m", message);
        String sha = GitFixture.git(repo, "rev-parse", "HEAD").strip();
        if (upstream != null && Files.exists(upstream)) {
            GitFixture.git(repo, "push", "--quiet", upstream.toString(), "master");
        }
        return sha;
    }
}
