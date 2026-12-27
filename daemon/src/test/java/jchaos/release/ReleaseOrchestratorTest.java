package jchaos.release;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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
import jchaos.git.MirrorManager;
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
 * End-to-end integration tests for release orchestration and the version bump.
 */
class ReleaseOrchestratorTest {

    private static final Instant T0 = Instant.parse("2027-01-18T00:00:00Z"); // 1 day before 2027-01-19 release

    @TempDir
    Path tmp;

    private MutableClock clock;
    private SqliteStateStore store;
    private RecordingGitHubGateway gateway;
    private GitMirrorManager mirror;
    /** The names of the {@link MirrorManager} methods the release orchestrator called, in order. */
    private final List<String> orchestratorMirrorCalls = new ArrayList<>();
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
        MirrorManager recordingMirror = (MirrorManager) Proxy.newProxyInstance(
                MirrorManager.class.getClassLoader(), new Class<?>[] {MirrorManager.class}, (proxy, method, args) -> {
                    orchestratorMirrorCalls.add(method.getName());
                    try {
                        return method.invoke(mirror, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        releaseOrchestrator = new ReleaseOrchestrator(store, gateway, recordingMirror, alertEngine, config, clock);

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

        List<jchaos.store.Event> bumpOpened = store.eventsByType(jchaos.store.EventTypes.RELEASE_BUMP_OPENED, 0, 10);
        assertThat(bumpOpened).hasSize(1);
        assertThat(bumpOpened.get(0).bugId()).contains("jdk-11.0.34-ga");
        assertThat(bumpOpened.get(0).detailJson().orElseThrow())
                .contains("\"tag\":\"jdk-11.0.34-ga\"", "\"pr\":" + prNum);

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

        assertThat(store.eventsByType(jchaos.store.EventTypes.RELEASE_BRANCH_CUT, 0, 10))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.bugId()).contains("jdk-11.0.34-ga");
                    assertThat(e.detailJson().orElseThrow()).contains(
                            "\"tag\":\"jdk-11.0.34-ga\"",
                            "\"base_sha\":\"" + rec.baseSha() + "\"",
                            "\"branch\":\"" + rec.releaseBranch() + "\"");
                });

        List<jchaos.store.Event> verifying = store.eventsByType(jchaos.store.EventTypes.RELEASE_VERIFYING, 0, 10);
        assertThat(verifying).hasSize(1);
        assertThat(verifying.get(0).bugId()).contains("jdk-11.0.34-ga");
        assertThat(verifying.get(0).detailJson().orElseThrow())
                .contains("\"tag\":\"jdk-11.0.34-ga\"", "\"branch\":\"" + rec.releaseBranch() + "\"");
        assertThat(store.eventsByType(jchaos.store.EventTypes.RELEASE_TAGGED, 0, 10)).isEmpty();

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

        List<jchaos.store.Event> taggedEvents = store.eventsByType(jchaos.store.EventTypes.RELEASE_TAGGED, 0, 10);
        assertThat(taggedEvents).hasSize(1);
        assertThat(taggedEvents.get(0).bugId()).contains("jdk-11.0.34-ga");
        assertThat(taggedEvents.get(0).detailJson().orElseThrow())
                .contains("\"tag\":\"jdk-11.0.34-ga\"", "\"base_sha\":\"" + v34Sha + "\"");
    }

    @Test
    void failedCiJobsOfAReleaseAreRerunInsteadOfTheWholeRunAndTheReleaseIsTaggedWhenTheyPass() {
        clock.set(Instant.parse("2027-01-19T06:00:00Z"));
        watcher.tick();

        ReleaseRecord rec = releaseOrchestrator.readReleaseRecord("jdk-11.0.34-ga").orElseThrow();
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

        // Its failed jobs run again, the release keeps waiting and nothing is pushed
        assertThat(gateway.rerunRuns).containsExactly(3002L);
        assertThat(releaseOrchestrator.readReleaseRecord("jdk-11.0.34-ga").orElseThrow().state())
                .isEqualTo(ReleaseState.VERIFYING);
        assertThat(store.eventsByType(jchaos.store.EventTypes.VERIFICATION_FAILED, 0, 50)).isEmpty();
        assertThat(store.eventsByType(jchaos.store.EventTypes.CI_RETRIGGER, 0, 10))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.bugId()).contains("jdk-11.0.34-ga");
                    assertThat(e.detailJson().orElseThrow())
                            .contains("\"run_id\":3002", "\"count\":1", "\"cause\":\"ci_failed\"",
                                    "\"method\":\"rerun_failed_jobs\"");
                });

        // The re-run is in progress: the old run's timeout does not apply, the release waits
        clock.set(Instant.parse("2027-01-19T08:30:00Z"));
        gateway.workflowRunsMap.put(baseSha, List.of(
                new WorkflowRun(3002, "CI", baseSha, rec.releaseBranch(), "in_progress", Optional.empty(),
                        Instant.parse("2027-01-19T05:00:00Z"))
        ));
        watcher.tick();
        assertThat(releaseOrchestrator.readReleaseRecord("jdk-11.0.34-ga").orElseThrow().state())
                .isEqualTo(ReleaseState.VERIFYING);

        // The re-run passes
        gateway.workflowRunsMap.put(baseSha, List.of(
                new WorkflowRun(3002, "CI", baseSha, rec.releaseBranch(), "completed", Optional.of("success"),
                        Instant.parse("2027-01-19T05:00:00Z"))
        ));
        watcher.tick();

        assertThat(releaseOrchestrator.readReleaseRecord("jdk-11.0.34-ga").orElseThrow().state())
                .isEqualTo(ReleaseState.TAGGED);
        assertThat(gateway.pushedTags).contains("jdk-11.0.34-ga");
        assertThat(gateway.rerunRuns).containsExactly(3002L);
    }

    @Test
    void failingCiProducesVerificationFailureAndNoTagOnceTheRerunsAreUsedUp() {
        clock.set(Instant.parse("2027-01-19T06:00:00Z"));
        watcher.tick();

        ReleaseRecord rec = releaseOrchestrator.readReleaseRecord("jdk-11.0.34-ga").orElseThrow();
        assertThat(rec.state()).isEqualTo(ReleaseState.VERIFYING);

        Job releaseJob = store.activeJob("jdk-11.0.34-ga", JobKind.RELEASE).orElseThrow();
        store.run(Durability.NORMAL, w -> {
            w.transitionJob(releaseJob.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(releaseJob.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED));
        });

        // CI run fails, and keeps failing after the two re-runs of limits.max-ci-retriggers
        gateway.workflowRunsMap.put(baseSha, List.of(
                new WorkflowRun(3002, "CI", baseSha, rec.releaseBranch(), "completed", Optional.of("failure"), clock.instant())
        ));

        watcher.tick();
        watcher.tick();
        assertThat(gateway.rerunRuns).containsExactly(3002L, 3002L);
        assertThat(releaseOrchestrator.readReleaseRecord("jdk-11.0.34-ga").orElseThrow().state())
                .isEqualTo(ReleaseState.VERIFYING);

        watcher.tick();

        assertThat(gateway.rerunRuns).containsExactly(3002L, 3002L);
        ReleaseRecord failed = releaseOrchestrator.readReleaseRecord("jdk-11.0.34-ga").orElseThrow();
        assertThat(failed.state()).isEqualTo(ReleaseState.VERIFICATION_FAILED);
        assertThat(failed.reason()).isEqualTo("CI_FAILED");
        assertThat(gateway.pushedTags).doesNotContain("jdk-11.0.34-ga");
        List<jchaos.store.Event> events = store.eventsByType(jchaos.store.EventTypes.VERIFICATION_FAILED, 0, 50);
        assertThat(events).hasSize(1);
        assertThat(events.get(0).bugId()).contains("jdk-11.0.34-ga");
        assertThat(events.get(0).detailJson().orElseThrow()).contains("\"tag\":\"jdk-11.0.34-ga\"", "\"reason\":\"CI_FAILED\"");
    }

    @Test
    void ciNeverStartedTimesOutAndFailsVerification() {
        clock.set(Instant.parse("2027-01-19T06:00:00Z"));
        watcher.tick();

        ReleaseRecord rec = releaseOrchestrator.readReleaseRecord("jdk-11.0.34-ga").orElseThrow();
        assertThat(rec.state()).isEqualTo(ReleaseState.VERIFYING);

        Job releaseJob = store.activeJob("jdk-11.0.34-ga", JobKind.RELEASE).orElseThrow();
        store.run(Durability.NORMAL, w -> {
            w.transitionJob(releaseJob.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(releaseJob.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED));
        });

        // 10 minutes later (start-timeout is 15m): CI has not started, but still within timeout
        clock.set(Instant.parse("2027-01-19T06:10:00Z"));
        watcher.tick();

        ReleaseRecord stillVerifying = releaseOrchestrator.readReleaseRecord("jdk-11.0.34-ga").orElseThrow();
        assertThat(stillVerifying.state()).isEqualTo(ReleaseState.VERIFYING);

        // 20 minutes later (past start-timeout of 15m): CI never started
        clock.set(Instant.parse("2027-01-19T06:20:00Z"));
        watcher.tick();

        ReleaseRecord failed = releaseOrchestrator.readReleaseRecord("jdk-11.0.34-ga").orElseThrow();
        assertThat(failed.state()).isEqualTo(ReleaseState.VERIFICATION_FAILED);
        assertThat(failed.reason()).isEqualTo("CI_NOT_STARTED");
        assertThat(gateway.pushedTags).doesNotContain("jdk-11.0.34-ga");
        assertThat(store.eventsByType(jchaos.store.EventTypes.VERIFICATION_FAILED, 0, 50))
                .singleElement()
                .satisfies(e -> assertThat(e.detailJson().orElseThrow()).contains("\"reason\":\"CI_NOT_STARTED\""));
    }

    @Test
    void multipleDueEntriesReleasesLatestAndMarksEarlierAsMissed() {
        // Fast forward clock past two release dates: 2027-03-01 (11.0.34 and 11.0.35 both due)
        clock.set(Instant.parse("2027-03-01T00:00:00Z"));

        watcher.tick();

        // 11.0.34 is missed
        ReleaseRecord r34 = releaseOrchestrator.readReleaseRecord("jdk-11.0.34-ga").orElseThrow();
        assertThat(r34.state()).isEqualTo(ReleaseState.MISSED);
        assertThat(store.eventsByType(jchaos.store.EventTypes.RELEASE_MISSED, 0, 10))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.bugId()).contains("jdk-11.0.34-ga");
                    assertThat(e.detailJson().orElseThrow()).contains("\"tag\":\"jdk-11.0.34-ga\"");
                });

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
        assertThat(store.eventsByType(jchaos.store.EventTypes.RELEASE_VERIFYING, 0, 10))
                .singleElement()
                .satisfies(e -> assertThat(e.detailJson().orElseThrow())
                        .contains("\"tag\":\"" + tag + "\"", "\"branch\":\"" + customBranch + "\""));
        assertThat(store.eventsByType(jchaos.store.EventTypes.RELEASE_VERIFIED, 0, 10))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.bugId()).contains(tag);
                    assertThat(e.detailJson().orElseThrow()).contains(
                            "\"tag\":\"" + tag + "\"",
                            "\"branch\":\"" + customBranch + "\"",
                            "\"base_sha\":\"" + fixSha + "\"");
                });
        assertThat(store.eventsByType(jchaos.store.EventTypes.RELEASE_BRANCH_CUT, 0, 10)).isEmpty();
        assertThat(updated.baseSha()).isEqualTo(fixSha);
        assertThat(updated.releaseBranch()).isEqualTo(customBranch);

        Job releaseJob = store.latestJob(tag, JobKind.RELEASE).orElseThrow();
        List<jchaos.store.Event> queued = store.eventsByType(jchaos.store.EventTypes.JOB_QUEUED, 0, 10);
        assertThat(queued).hasSize(1);
        assertThat(queued.get(0).bugId()).contains(tag);
        assertThat(queued.get(0).jobId()).contains(releaseJob.jobId());
        assertThat(queued.get(0).detailJson().orElseThrow()).contains("\"kind\":\"release\"");
    }

    @Test
    void tagMessageListsOnlyBackportsMergedSincePreviousRelease() {
        String sha34 = advanceMaster("Backport JDK-8000001", "2027-01-18T12:00:00Z");
        mergeBackport("JDK-8000001", "First backport", sha34);
        cutVerifyAndTag("jdk-11.0.34-ga", sha34, Instant.parse("2027-01-19T06:00:00Z"));

        String sha35 = advanceMaster("Backport JDK-8000002", "2027-02-15T12:00:00Z");
        mergeBackport("JDK-8000002", "Second backport", sha35);
        cutVerifyAndTag("jdk-11.0.35-ga", sha35, Instant.parse("2027-02-16T06:00:00Z"));

        String first = tagMessage("jdk-11.0.34-ga");
        assertThat(first).contains("Backports (1):", "* JDK-8000001: First backport");

        String second = tagMessage("jdk-11.0.35-ga");
        assertThat(second).contains("Previous release: jdk-11.0.34-ga", "Backports (1):", "* JDK-8000002: Second backport");
        assertThat(second).doesNotContain("JDK-8000001");
    }

    @Test
    void tagMessageCutsBackportListAtFiftyAndCountsTheRest() {
        String sha34 = advanceMaster("Fifty five backports", "2027-01-18T12:00:00Z");
        for (int i = 0; i < 55; i++) {
            mergeBackport("JDK-80001%02d".formatted(i), "Backport " + i, sha34);
        }
        cutVerifyAndTag("jdk-11.0.34-ga", sha34, Instant.parse("2027-01-19T06:00:00Z"));

        String message = tagMessage("jdk-11.0.34-ga");
        assertThat(message).contains("Backports (55):").contains("... and 5 more\n");
        assertThat(message.lines().filter(l -> l.startsWith("* JDK-")).count()).isEqualTo(50);
    }

    @Test
    void releaseBranchTipDriftedFromBaseShaStillTagsBaseShaWithAlertAndTagMessageNote() {
        String tag = "jdk-11.0.34-ga";
        String driftedTip = "9999999999999999999999999999999999999999";
        cutAndSucceed(tag);
        String releaseBranch = releaseOrchestrator.readReleaseRecord(tag).orElseThrow().releaseBranch();

        // Someone pushed to the release branch after the cut
        gateway.remoteBranchesMap.put(releaseBranch, driftedTip);
        watcher.tick();

        assertThat(releaseOrchestrator.readReleaseRecord(tag).orElseThrow().state()).isEqualTo(ReleaseState.TAGGED);
        assertThat(GitFixture.git(jchaos.git.GitCommand.mirrorPath(tmp.resolve("home")), "rev-list", "-n", "1", tag).strip())
                .isEqualTo(baseSha);
        assertThat(tagMessage(tag)).contains("release branch tip " + driftedTip + " differs from base SHA " + baseSha);
        assertThat(store.eventsByType(jchaos.store.EventTypes.ALERT_RAISED, 0, 50))
                .anyMatch(e -> e.detailJson().orElse("").contains("release_branch_drift"));
    }

    @Test
    void releaseBranchTipEqualToBaseShaRaisesNoDriftAlertAndLeavesTagMessageUnchanged() {
        String tag = "jdk-11.0.34-ga";
        cutAndSucceed(tag);
        watcher.tick();

        assertThat(releaseOrchestrator.readReleaseRecord(tag).orElseThrow().state()).isEqualTo(ReleaseState.TAGGED);
        assertThat(tagMessage(tag)).doesNotContain("differs from base SHA");
        assertThat(store.eventsByType(jchaos.store.EventTypes.ALERT_RAISED, 0, 50))
                .noneMatch(e -> e.detailJson().orElse("").contains("release_branch_drift"));
    }

    @Test
    void originIsFetchedBeforeTheBackportsAreCollectedForTheTagMessage() {
        String tag = "jdk-11.0.34-ga";
        cutAndSucceed(tag);
        mergeBackport("JDK-8000001", "First backport", baseSha);

        orchestratorMirrorCalls.clear();
        watcher.tick();

        assertThat(releaseOrchestrator.readReleaseRecord(tag).orElseThrow().state()).isEqualTo(ReleaseState.TAGGED);
        assertThat(orchestratorMirrorCalls.stream().filter("fetchOrigin"::equals).count()).isEqualTo(1);
        assertThat(orchestratorMirrorCalls.indexOf("fetchOrigin")).isLessThan(orchestratorMirrorCalls.indexOf("isAncestor"));
    }

    @Test
    void originIsFetchedBeforeTheBackportsAreCollectedWhenTheTagIsAlreadyOnOrigin() {
        String tag = "jdk-11.0.34-ga";
        cutAndSucceed(tag);
        mergeBackport("JDK-8000001", "First backport", baseSha);
        gateway.remoteTagsMap.put(tag, baseSha);

        orchestratorMirrorCalls.clear();
        watcher.tick();

        assertThat(releaseOrchestrator.readReleaseRecord(tag).orElseThrow().state()).isEqualTo(ReleaseState.TAGGED);
        assertThat(orchestratorMirrorCalls.stream().filter("fetchOrigin"::equals).count()).isEqualTo(1);
        assertThat(orchestratorMirrorCalls.indexOf("fetchOrigin")).isLessThan(orchestratorMirrorCalls.indexOf("isAncestor"));
    }

    @Test
    void aMergeCommitStillMissingFromTheMirrorAfterTheFetchIsLeftOutOfTheTagMessage() {
        String tag = "jdk-11.0.34-ga";
        cutAndSucceed(tag);
        mergeBackport("JDK-8000001", "First backport", baseSha);
        mergeBackport("JDK-8000002", "Unknown merge commit", "2222222222222222222222222222222222222222");

        watcher.tick();

        assertThat(releaseOrchestrator.readReleaseRecord(tag).orElseThrow().state()).isEqualTo(ReleaseState.TAGGED);
        assertThat(tagMessage(tag)).contains("Backports (1):", "* JDK-8000001: First backport").doesNotContain("JDK-8000002");
    }

    /** Cuts the release at {@code baseSha} and makes the release job and the CI run succeed, without ticking again. */
    private void cutAndSucceed(String tag) {
        clock.set(Instant.parse("2027-01-19T06:00:00Z"));
        watcher.tick();
        ReleaseRecord rec = releaseOrchestrator.readReleaseRecord(tag).orElseThrow();
        assertThat(rec.state()).isEqualTo(ReleaseState.VERIFYING);
        Job releaseJob = store.activeJob(tag, JobKind.RELEASE).orElseThrow();
        gateway.workflowRunsMap.put(baseSha, List.of(
                new WorkflowRun(3001, "CI", baseSha, rec.releaseBranch(), "completed", Optional.of("success"), clock.instant())));
        store.run(Durability.NORMAL, w -> {
            w.transitionJob(releaseJob.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(releaseJob.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED));
        });
    }

    /** A new commit on master, on origin and in the mirror. */
    private String advanceMaster(String message, String isoDate) {
        String sha = commit(upstreamSource, message, isoDate);
        GitFixture.git(upstreamSource, "push", "--quiet", origin.toString(), "master");
        mirror.fetchOrigin();
        gateway.remoteBranchesMap.put("master", sha);
        return sha;
    }

    private void mergeBackport(String bugId, String title, String mergeSha) {
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, title, "1111111111111111111111111111111111111111"));
            w.updateCandidate(bugId, Optional.empty(), CandidatePatch.status(CandidateStatus.MERGED).setMergeCommit(mergeSha));
        });
    }

    /** Cuts the release at {@code sha} on the schedule date, lets the release job and CI succeed, and tags it. */
    private void cutVerifyAndTag(String tag, String sha, Instant at) {
        clock.set(at);
        watcher.tick();
        ReleaseRecord rec = releaseOrchestrator.readReleaseRecord(tag).orElseThrow();
        assertThat(rec.state()).isEqualTo(ReleaseState.VERIFYING);
        Job releaseJob = store.activeJob(tag, JobKind.RELEASE).orElseThrow();
        gateway.workflowRunsMap.put(sha, List.of(
                new WorkflowRun(3001, "CI", sha, rec.releaseBranch(), "completed", Optional.of("success"), clock.instant())));
        store.run(Durability.NORMAL, w -> {
            w.transitionJob(releaseJob.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(releaseJob.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED));
        });
        watcher.tick();
        assertThat(releaseOrchestrator.readReleaseRecord(tag).orElseThrow().state()).isEqualTo(ReleaseState.TAGGED);
    }

    private String tagMessage(String tag) {
        return GitFixture.git(jchaos.git.GitCommand.mirrorPath(tmp.resolve("home")), "tag", "-l", "--format=%(contents)", tag);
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
