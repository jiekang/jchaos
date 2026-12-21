package jchaos.prod;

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
import jchaos.gate.CiTracker;
import jchaos.gate.MergeGate;
import jchaos.gate.train.MergeTrain;
import jchaos.git.DefaultProcessRunner;
import jchaos.git.GitMirrorManager;
import jchaos.git.IntakeRepository;
import jchaos.git.MirrorLock;
import jchaos.github.IssueSnapshot;
import jchaos.github.Labels;
import jchaos.github.Markers;
import jchaos.github.OpContext;
import jchaos.github.WorkflowJob;
import jchaos.github.WorkflowRun;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.TriageVerdict;
import jchaos.pr.Janitor;
import jchaos.pr.ResultProcessor;
import jchaos.store.Candidate;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.JobPatch;
import jchaos.store.NewCandidate;
import jchaos.store.NewJob;
import jchaos.store.SqliteStateStore;
import jchaos.watch.CiEvidenceCollector;
import jchaos.watch.CiEvidenceService;
import jchaos.watch.CiEvidenceStore;
import jchaos.watch.CiFailureLog;
import jchaos.watch.LedgerWatcher;
import jchaos.watch.prereq.PrerequisiteService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WP4.7: Production pipeline integration test verifying end-to-end scenarios of Phase 4
 * on a fixed/mutable clock.
 */
class ProductionPipelineTest {

    private static final Instant T0 = Instant.parse("2026-12-02T12:00:00Z");

    @TempDir
    Path tmp;

    private Path upstreamSource;
    private Path upstream;
    private Path origin;
    private MutableClock clock;
    private SqliteStateStore store;
    private RecordingGitHubGateway gateway;
    private JchaosConfig config;
    private GitMirrorManager mirror;
    private IntakeRepository intake;
    private PrerequisiteService prereqService;
    private CiTracker ciTracker;
    private MergeGate mergeGate;
    private ResultProcessor resultProcessor;
    private MergeTrain mergeTrain;
    private Janitor janitor;
    private LedgerWatcher watcher;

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

        // Set up upstream and origin bare repos
        Files.createDirectories(upstreamSource);
        GitFixture.git(upstreamSource, "init", "--quiet", "--initial-branch=master");
        GitFixture.write(upstreamSource, "src/Main.java", "public class Main {}\n");
        GitFixture.git(upstreamSource, "add", "-A");
        baseSha = commit(upstreamSource, "8000000: initial base", "2026-11-01T12:00:00Z");

        GitFixture.git(tmp, "clone", "--quiet", "--bare", upstreamSource.toString(), upstream.toString());
        GitFixture.git(tmp, "clone", "--quiet", "--bare", upstreamSource.toString(), origin.toString());

        store = SqliteStateStore.open(home.resolve("state.db"), clock);

        config = TestConfig.of(home, Map.of(
                "jchaos.mode", "production",
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.limits.max-fix-attempts", "3",
                "jchaos.limits.max-ci-retriggers", "2",
                "jchaos.limits.max-prerequisite-depth", "5",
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

        intake = new IntakeRepository(runner, home, lock);
        prereqService = new PrerequisiteService(mirror, config);
        ciTracker = new CiTracker(store, gateway, config, clock);
        mergeGate = new MergeGate(store, mirror);
        resultProcessor = new ResultProcessor(store, gateway, mirror, intake, prereqService, config, clock);
        mergeTrain = new MergeTrain(store, gateway, mirror, mergeGate, prereqService, resultProcessor, config, clock);
        janitor = new Janitor(store, gateway, config, clock, resultProcessor);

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
                null,
                null);
    }

    @AfterEach
    void tearDown() {
        if (store != null) {
            store.close();
        }
    }

    @Test
    void candidateGoesFromQueuedToMergedThroughAuthorReviewGateAndSquashMerge() {
        String bugId = "JDK-8000001";
        String upstreamSha = commit(upstreamSource, "8000001: Fix memory leak", "2026-11-05T12:00:00Z");
        mirror.fetchUpstream();

        // 1. Candidate is queued
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, "Fix memory leak", upstreamSha));
            w.updateCandidate(bugId, Optional.empty(), jchaos.store.CandidatePatch.create()
                    .setStatus(CandidateStatus.QUEUED)
                    .setTriage(TriageVerdict.ACCEPT, "Accepted bug")
                    .setIssueNumber(101));
        });

        // Ensure issue in gateway
        gateway.ensureIssue(OpContext.bug(bugId), new Markers.BackportMarker(bugId, upstreamSha), "Backport " + bugId, "body", Set.of(Labels.BACKPORT, CandidateStatus.QUEUED.label()));

        // 2. Watcher triggers author job (T2)
        watcher.tick();
        Optional<Job> authorJobOpt = store.activeJob(bugId, JobKind.AUTHOR);
        assertThat(authorJobOpt).isPresent();
        String authorJobId = authorJobOpt.get().jobId();

        // Create a commit in mirror for the backport
        String backportHeadSha = commit(upstreamSource, "8000001: Backport fix memory leak", "2026-11-06T12:00:00Z");
        mirror.fetchUpstream();

        // Author job finishes READY
        String authorResultJson = """
                {
                  "schema": "jchaos.result.v1",
                  "kind": "author",
                  "bug_id": "JDK-8000001",
                  "outcome": "READY",
                  "head_sha": "%s",
                  "summary": "Clean backport",
                  "adaptations": ["adjusted patch"],
                  "build": { "status": "pass" }
                }
                """.formatted(backportHeadSha);

        store.run(Durability.NORMAL, w -> {
            w.transitionJob(authorJobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(authorJobId, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson(authorResultJson));
        });

        // 3. Watcher processes author result -> pushes branch, opens PR, queues REVIEW (T4)
        watcher.tick();

        Candidate candAfterAuthor = store.candidate(bugId).orElseThrow();
        assertThat(candAfterAuthor.status()).isEqualTo(CandidateStatus.REVIEWING);
        assertThat(candAfterAuthor.prNumber()).isPresent();
        int prNumber = candAfterAuthor.prNumber().getAsInt();

        // 4. Review job completes with APPROVE
        Optional<Job> reviewJobOpt = store.activeJob(bugId, JobKind.REVIEW);
        assertThat(reviewJobOpt).isPresent();
        String reviewJobId = reviewJobOpt.get().jobId();

        String reviewResultJson = """
                {
                  "schema": "jchaos.result.v1",
                  "kind": "review",
                  "bug_id": "JDK-8000001",
                  "outcome": "APPROVE",
                  "head_sha": "%s",
                  "summary": "Looks good to me",
                  "findings": [],
                  "tests": { "status": "pass" }
                }
                """.formatted(backportHeadSha);

        store.run(Durability.NORMAL, w -> {
            w.transitionJob(reviewJobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(reviewJobId, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson(reviewResultJson));
        });

        // 5. Watcher processes review result -> sets review:approved label
        // Fake CI workflow run passing on GitHub
        gateway.workflowRunsMap.put(backportHeadSha, List.of(
                new WorkflowRun(1001, "CI", backportHeadSha, "backport/JDK-8000001-fix-memory-leak", "completed", Optional.of("success"), Instant.now())
        ));

        watcher.tick();

        // Merge train advances -> PR is squash-merged
        Candidate candFinal = store.candidate(bugId).orElseThrow();
        assertThat(candFinal.status()).isEqualTo(CandidateStatus.MERGED);
        assertThat(gateway.mergedPulls).contains(String.valueOf(prNumber));

        // Issue closed with COMPLETED
        IssueSnapshot finalIssue = gateway.issue(101).orElseThrow();
        assertThat(finalIssue.open()).isFalse();
    }

    @Test
    void reviewRequestChangesTriggersFixLoopAndEventuallyMerges() {
        String bugId = "JDK-8000002";
        String upstreamSha = commit(upstreamSource, "8000002: Bug two", "2026-11-05T12:00:00Z");
        mirror.fetchUpstream();

        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, "Bug two", upstreamSha));
            w.updateCandidate(bugId, Optional.empty(), jchaos.store.CandidatePatch.create()
                    .setStatus(CandidateStatus.QUEUED)
                    .setTriage(TriageVerdict.ACCEPT, "Accepted bug")
                    .setIssueNumber(102));
        });
        gateway.ensureIssue(OpContext.bug(bugId), new Markers.BackportMarker(bugId, upstreamSha), "Backport " + bugId, "body", Set.of(Labels.BACKPORT, CandidateStatus.QUEUED.label()));

        // T2 Author
        watcher.tick();
        Job authorJob = store.activeJob(bugId, JobKind.AUTHOR).orElseThrow();
        String sha1 = commit(upstreamSource, "8000002: Initial backport", "2026-11-06T12:00:00Z");
        mirror.fetchUpstream();

        store.run(Durability.NORMAL, w -> {
            w.transitionJob(authorJob.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(authorJob.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("""
                    {
                      "schema": "jchaos.result.v1",
                      "kind": "author",
                      "bug_id": "JDK-8000002",
                      "outcome": "READY",
                      "head_sha": "%s",
                      "summary": "Initial",
                      "build": { "status": "pass" }
                    }
                    """.formatted(sha1)));
        });

        // Open PR & queue review
        watcher.tick();
        Candidate cand = store.candidate(bugId).orElseThrow();
        assertThat(cand.status()).isEqualTo(CandidateStatus.REVIEWING);
        int prNumber = cand.prNumber().getAsInt();

        // Review requests changes
        Job reviewJob1 = store.activeJob(bugId, JobKind.REVIEW).orElseThrow();
        store.run(Durability.NORMAL, w -> {
            w.transitionJob(reviewJob1.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(reviewJob1.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("""
                    { "schema": "jchaos.result.v1", "kind": "review", "bug_id": "JDK-8000002", "outcome": "REQUEST_CHANGES", "summary": "Fix needed", "findings": [{"severity": "major", "file": "src/Main.java", "note": "error"}] }
                    """));
        });

        // Watcher processes review -> status becomes FIXING and queues FIX job (attempt 1)
        watcher.tick();
        Candidate candFixing = store.candidate(bugId).orElseThrow();
        assertThat(candFixing.status()).isEqualTo(CandidateStatus.FIXING);
        Job fixJob = store.activeJob(bugId, JobKind.FIX).orElseThrow();
        assertThat(fixJob.attempt()).isEqualTo(1);

        // Fix job completes with READY and new sha2
        String sha2 = commit(upstreamSource, "8000002: Fixed backport", "2026-11-07T12:00:00Z");
        mirror.fetchUpstream();

        store.run(Durability.NORMAL, w -> {
            w.transitionJob(fixJob.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(fixJob.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("""
                    {
                      "schema": "jchaos.result.v1",
                      "kind": "fix",
                      "bug_id": "JDK-8000002",
                      "outcome": "READY",
                      "head_sha": "%s",
                      "summary": "Fixed",
                      "build": { "status": "pass" }
                    }
                    """.formatted(sha2)));
        });

        // Watcher processes fix -> pushes sha2 to PR branch, queues REVIEW 2
        watcher.tick();
        Job reviewJob2 = store.activeJob(bugId, JobKind.REVIEW).orElseThrow();

        // Review 2 approves
        store.run(Durability.NORMAL, w -> {
            w.transitionJob(reviewJob2.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(reviewJob2.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("""
                    {
                      "schema": "jchaos.result.v1",
                      "kind": "review",
                      "bug_id": "JDK-8000002",
                      "outcome": "APPROVE",
                      "head_sha": "%s",
                      "summary": "Approved",
                      "findings": [],
                      "tests": { "status": "pass" }
                    }
                    """.formatted(sha2)));
        });

        gateway.workflowRunsMap.put(sha2, List.of(
                new WorkflowRun(1002, "CI", sha2, cand.branch().get(), "completed", Optional.of("success"), Instant.now())
        ));

        watcher.tick();

        Candidate candMerged = store.candidate(bugId).orElseThrow();
        assertThat(candMerged.status()).isEqualTo(CandidateStatus.MERGED);
        assertThat(gateway.mergedPulls).contains(String.valueOf(prNumber));
    }

    @Test
    void cannotBackportWithPrerequisitesBlocksAndPromotesOnPrereqMerge() {
        String bugA = "JDK-8000003";
        String bugB = "JDK-8000004"; // Prerequisite

        String shaB = commit(upstreamSource, "8000004: Prereq bug B", "2026-11-04T12:00:00Z");
        String shaA = commit(upstreamSource, "8000003: Dependent bug A", "2026-11-05T12:00:00Z");
        mirror.fetchUpstream();

        // Insert Candidate A
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugA, "Dependent bug A", shaA));
            w.updateCandidate(bugA, Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.QUEUED));
        });

        // Candidate A starts authoring
        watcher.tick();
        Job authorA = store.activeJob(bugA, JobKind.AUTHOR).orElseThrow();

        // Author A finishes CANNOT_BACKPORT referencing prerequisite JDK-8000004
        store.run(Durability.NORMAL, w -> {
            w.transitionJob(authorA.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(authorA.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("""
                    {
                      "schema": "jchaos.result.v1",
                      "kind": "author",
                      "bug_id": "JDK-8000003",
                      "outcome": "CANNOT_BACKPORT",
                      "summary": "Needs JDK-8000004",
                      "prerequisites": [{"bug_id": "JDK-8000004", "commit": "%s"}]
                    }
                    """.formatted(shaB)));
        });

        // Watcher processes result: A becomes BLOCKED, B is auto-discovered & created as QUEUED
        watcher.tick();

        Candidate stateA = store.candidate(bugA).orElseThrow();
        assertThat(stateA.status()).isEqualTo(CandidateStatus.BLOCKED);

        Candidate stateB = store.candidate(bugB).orElseThrow();
        assertThat(stateB.status()).isEqualTo(CandidateStatus.DISCOVERED);

        // Fast-forward candidate B through Triage, Author & Merge
        store.run(Durability.NORMAL, w -> w.updateCandidate(bugB, Optional.empty(), jchaos.store.CandidatePatch.create()
                .setStatus(CandidateStatus.QUEUED)
                .setTriage(TriageVerdict.ACCEPT, "Accepted prereq")));
        watcher.tick();
        Job authorB = store.activeJob(bugB, JobKind.AUTHOR).orElseThrow();
        String backportShaB = commit(upstreamSource, "8000004: Backport B", "2026-11-06T12:00:00Z");
        mirror.fetchUpstream();

        store.run(Durability.NORMAL, w -> {
            w.transitionJob(authorB.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(authorB.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("""
                    {
                      "schema": "jchaos.result.v1",
                      "kind": "author",
                      "bug_id": "JDK-8000004",
                      "outcome": "READY",
                      "head_sha": "%s",
                      "summary": "B ready",
                      "build": { "status": "pass" }
                    }
                    """.formatted(backportShaB)));
        });

        watcher.tick(); // Opens PR for B
        Job reviewB = store.activeJob(bugB, JobKind.REVIEW).orElseThrow();
        store.run(Durability.NORMAL, w -> {
            w.transitionJob(reviewB.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(reviewB.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("""
                    {
                      "schema": "jchaos.result.v1",
                      "kind": "review",
                      "bug_id": "JDK-8000004",
                      "outcome": "APPROVE",
                      "head_sha": "%s",
                      "summary": "Approved",
                      "findings": [],
                      "tests": { "status": "pass" }
                    }
                    """.formatted(backportShaB)));
        });

        gateway.workflowRunsMap.put(backportShaB, List.of(
                new WorkflowRun(1004, "CI", backportShaB, "backport/JDK-8000004-backport-b", "completed", Optional.of("success"), Instant.now())
        ));

        // Advance train: merges B and automatically promotes blocked candidate A to QUEUED!
        watcher.tick();

        assertThat(store.candidate(bugB).orElseThrow().status()).isEqualTo(CandidateStatus.MERGED);
        assertThat(store.candidate(bugA).orElseThrow().status()).isEqualTo(CandidateStatus.QUEUED);

        // Candidate A is now queued for authoring without consuming previous attempt count!
        watcher.tick();
        assertThat(store.activeJob(bugA, JobKind.AUTHOR)).isPresent();
    }

    @Test
    void flakyCiProducesCiUnrelatedEmptyRetriggerAndLaterMerge() {
        String bugId = "JDK-8000005";
        String upstreamSha = commit(upstreamSource, "8000005: Flaky test fix", "2026-11-05T12:00:00Z");
        mirror.fetchUpstream();

        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, "Flaky test fix", upstreamSha));
            w.updateCandidate(bugId, Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.QUEUED));
        });

        watcher.tick();
        Job authorJob = store.activeJob(bugId, JobKind.AUTHOR).orElseThrow();
        String sha1 = commit(upstreamSource, "8000005: Initial backport", "2026-11-06T12:00:00Z");
        mirror.fetchUpstream();

        store.run(Durability.NORMAL, w -> {
            w.transitionJob(authorJob.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(authorJob.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("""
                    {
                      "schema": "jchaos.result.v1",
                      "kind": "author",
                      "bug_id": "JDK-8000005",
                      "outcome": "READY",
                      "head_sha": "%s",
                      "summary": "Initial",
                      "build": { "status": "pass" }
                    }
                    """.formatted(sha1)));
        });

        watcher.tick(); // PR open, review queued
        Job reviewJob = store.activeJob(bugId, JobKind.REVIEW).orElseThrow();
        store.run(Durability.NORMAL, w -> {
            w.transitionJob(reviewJob.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(reviewJob.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("""
                    {
                      "schema": "jchaos.result.v1",
                      "kind": "review",
                      "bug_id": "JDK-8000005",
                      "outcome": "APPROVE",
                      "head_sha": "%s",
                      "summary": "Approved",
                      "findings": [],
                      "tests": { "status": "pass" }
                    }
                    """.formatted(sha1)));
        });

        // CI failure on GitHub
        gateway.workflowRunsMap.put(sha1, List.of(
                new WorkflowRun(1005, "CI", sha1, "backport/JDK-8000005-flaky-test-fix", "completed", Optional.of("failure"), Instant.now())
        ));

        // Watcher detects CI failure -> queues FIX job (attempt 1) with CI failure context
        watcher.tick();
        Candidate candFixing = store.candidate(bugId).orElseThrow();
        assertThat(candFixing.status()).isEqualTo(CandidateStatus.FIXING);

        Job fixJob = store.activeJob(bugId, JobKind.FIX).orElseThrow();
        // Fix job diagnoses outcome: CI_UNRELATED
        store.run(Durability.NORMAL, w -> {
            w.transitionJob(fixJob.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(fixJob.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("""
                    { "schema": "jchaos.result.v1", "kind": "fix", "bug_id": "JDK-8000005", "outcome": "CI_UNRELATED", "summary": "Flaky infra timeout" }
                    """));
        });

        // Watcher processes CI_UNRELATED -> pushes empty retrigger commit, increments ciRetriggers count
        watcher.tick();
        Candidate candRetriggered = store.candidate(bugId).orElseThrow();
        assertThat(candRetriggered.ciRetriggers()).isEqualTo(1);
        assertThat(candRetriggered.status()).isEqualTo(CandidateStatus.PR_OPEN);

        // Next CI run on retriggered head passes
        String retriggeredSha = gateway.remoteBranchesMap.get(candRetriggered.branch().get());
        gateway.workflowRunsMap.put(retriggeredSha, List.of(
                new WorkflowRun(1006, "CI", retriggeredSha, candRetriggered.branch().get(), "completed", Optional.of("success"), Instant.now())
        ));

        watcher.tick();

        assertThat(store.candidate(bugId).orElseThrow().status()).isEqualTo(CandidateStatus.MERGED);
    }

    @Test
    void theWatchCycleWritesThePrivateCiEvidenceOfATestFailureAndDeletesItWhenThePrIsMerged() throws IOException {
        String bugId = "JDK-8000007";
        String upstreamSha = commit(upstreamSource, "8000007: Failing test fix", "2026-11-05T12:00:00Z");
        mirror.fetchUpstream();
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, "Failing test fix", upstreamSha));
            w.updateCandidate(bugId, Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.QUEUED));
        });
        watcher.tick();
        Job authorJob = store.activeJob(bugId, JobKind.AUTHOR).orElseThrow();
        String sha1 = commit(upstreamSource, "8000007: Initial backport", "2026-11-06T12:00:00Z");
        mirror.fetchUpstream();
        store.run(Durability.NORMAL, w -> {
            w.transitionJob(authorJob.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(authorJob.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("""
                    {"schema": "jchaos.result.v1", "kind": "author", "bug_id": "JDK-8000007", "outcome": "READY",
                     "head_sha": "%s", "summary": "Initial", "build": { "status": "pass" }}
                    """.formatted(sha1)));
        });
        watcher.tick(); // PR open

        Candidate open = store.candidate(bugId).orElseThrow();
        String head = gateway.remoteBranchesMap.get(open.branch().orElseThrow());
        Job reviewJob = store.activeJob(bugId, JobKind.REVIEW).orElseThrow();
        store.run(Durability.NORMAL, w -> {
            w.transitionJob(reviewJob.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(reviewJob.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("""
                    {"schema": "jchaos.result.v1", "kind": "review", "bug_id": "JDK-8000007", "outcome": "APPROVE",
                     "head_sha": "%s", "summary": "Looks good", "tests": { "status": "pass" }}
                    """.formatted(head)));
        });
        gateway.workflowRunsMap.put(head, List.of(
                new WorkflowRun(1007, "CI", head, open.branch().get(), "completed", Optional.of("failure"), Instant.now())));
        gateway.workflowJobsMap.put(1007L, List.of(
                new WorkflowJob(7001, "build-linux-x64", "completed", Optional.of("success")),
                new WorkflowJob(7002, "test-linux-x64", "completed", Optional.of("failure"))));
        gateway.jobLogsMap.put(7002L, "java.lang.AssertionError in LinuxTest\n");

        CiEvidenceStore evidence = new CiEvidenceStore(config);
        LedgerWatcher evidenceWatcher = new LedgerWatcher(
                store, gateway, config, clock, prereqService, ciTracker, resultProcessor, mergeTrain, janitor, mirror,
                null, null, new CiEvidenceService(store, config, new CiEvidenceCollector(gateway, config), evidence));

        evidenceWatcher.tick();

        Path directory = evidence.directory(open.prNumber().getAsInt(), head, 1007);
        assertThat(directory.resolve("ci-failure.log")).exists();
        assertThat(CiFailureLog.section(Files.readString(directory.resolve("ci-failure.log")), "test-linux-x64"))
                .contains("java.lang.AssertionError in LinuxTest\n");
        assertThat(evidence.launchFiles(open.prNumber().getAsInt(), head, 1007)).isPresent();

        store.run(Durability.NORMAL, w -> w.updateCandidate(
                bugId, Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.MERGED)));
        evidenceWatcher.tick();

        assertThat(directory).doesNotExist();
    }

    @Test
    void ciNeverStartedTimesOutAndFailsWithCiUnavailable() {
        String bugId = "JDK-8000006";
        String upstreamSha = commit(upstreamSource, "8000006: Bug six", "2026-11-05T12:00:00Z");
        mirror.fetchUpstream();

        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, "Bug six", upstreamSha));
            w.updateCandidate(bugId, Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.QUEUED));
        });

        watcher.tick();
        Job authorJob = store.activeJob(bugId, JobKind.AUTHOR).orElseThrow();
        String sha1 = commit(upstreamSource, "8000006: Backport six", "2026-11-06T12:00:00Z");
        mirror.fetchUpstream();

        store.run(Durability.NORMAL, w -> {
            w.transitionJob(authorJob.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(authorJob.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("""
                    {
                      "schema": "jchaos.result.v1",
                      "kind": "author",
                      "bug_id": "JDK-8000006",
                      "outcome": "READY",
                      "head_sha": "%s",
                      "summary": "Ready",
                      "build": { "status": "pass" }
                    }
                    """.formatted(sha1)));
        });

        watcher.tick(); // PR open

        // Fast forward clock past startTimeout (15 minutes) twice to exhaust max-ci-retriggers (2)
        clock.advance(Duration.ofMinutes(20));
        watcher.tick(); // Retrigger 1

        clock.advance(Duration.ofMinutes(20));
        watcher.tick(); // Retrigger 2

        clock.advance(Duration.ofMinutes(20));
        watcher.tick(); // Retriggers exhausted -> FAILS with CI_UNAVAILABLE

        Candidate cand = store.candidate(bugId).orElseThrow();
        assertThat(cand.status()).isEqualTo(CandidateStatus.FAILED);
        assertThat(cand.failureReason().orElse("")).contains("CI_UNAVAILABLE");
    }

    @Test
    void prerequisiteCycleOrMaxDepthFailsCandidate() {
        String bugCycle = "JDK-8000007";
        String upstreamSha = commit(upstreamSource, "8000007: Bug seven", "2026-11-05T12:00:00Z");
        mirror.fetchUpstream();

        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugCycle, "Bug seven", upstreamSha));
            w.updateCandidate(bugCycle, Optional.empty(), jchaos.store.CandidatePatch.create()
                    .setStatus(CandidateStatus.DISCOVERED));
        });

        // Triage result introduces a cycle (JDK-8000007 depends on JDK-8000007)
        String jobId = "triage-job-1";
        store.run(Durability.NORMAL, w -> {
            w.insertJob(new NewJob(jobId, bugCycle, JobKind.TRIAGE, bugCycle + upstreamSha));
            w.transitionJob(jobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(jobId, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("""
                    {
                      "schema": "jchaos.result.v1",
                      "kind": "triage",
                      "bug_id": "JDK-8000007",
                      "outcome": "ACCEPT",
                      "security": false,
                      "summary": "Cycle prereq",
                      "prerequisites": [{"bug_id": "JDK-8000007", "commit": "0000000000000000000000000000000000000000"}]
                    }
                    """));
        });

        watcher.tick();

        Candidate cand = store.candidate(bugCycle).orElseThrow();
        assertThat(cand.status()).isEqualTo(CandidateStatus.FAILED);
        assertThat(cand.failureReason().orElse("")).containsIgnoringCase("cycle");
    }

    @Test
    void theWatchCycleEnqueuesCiAssessJobAndSuppressesT8WhenT15AppliesAndFiresT8AfterwardsWhenNoWaiverGranted() {
        String bugId = "JDK-8000008";
        String upstreamSha = commit(upstreamSource, "8000008: Bug eight", "2026-11-05T12:00:00Z");
        mirror.fetchUpstream();

        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, "Bug eight", upstreamSha));
            w.updateCandidate(bugId, Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.QUEUED));
        });

        watcher.tick();
        Job authorJob = store.activeJob(bugId, JobKind.AUTHOR).orElseThrow();
        String sha1 = commit(upstreamSource, "8000008: Backport eight", "2026-11-06T12:00:00Z");
        mirror.fetchUpstream();

        store.run(Durability.NORMAL, w -> {
            w.transitionJob(authorJob.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(authorJob.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("""
                    {
                      "schema": "jchaos.result.v1",
                      "kind": "author",
                      "bug_id": "JDK-8000008",
                      "outcome": "READY",
                      "head_sha": "%s",
                      "summary": "Ready",
                      "build": { "status": "pass" }
                    }
                    """.formatted(sha1)));
        });

        watcher.tick(); // PR open, review queued
        Job reviewJob = store.activeJob(bugId, JobKind.REVIEW).orElseThrow();
        store.run(Durability.NORMAL, w -> {
            w.transitionJob(reviewJob.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(reviewJob.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("""
                    {
                      "schema": "jchaos.result.v1",
                      "kind": "review",
                      "bug_id": "JDK-8000008",
                      "outcome": "APPROVE",
                      "head_sha": "%s",
                      "summary": "Approved",
                      "findings": [],
                      "tests": { "status": "pass" }
                    }
                    """.formatted(sha1)));
        });

        // CI failure with only test-* job
        gateway.workflowRunsMap.put(sha1, List.of(
                new WorkflowRun(1008, "CI", sha1, "backport/JDK-8000008-bug-eight", "completed", Optional.of("failure"), Instant.now())
        ));
        gateway.workflowJobsMap.put(1008L, List.of(
                new WorkflowJob(8001, "build-linux-x64", "completed", Optional.of("success")),
                new WorkflowJob(8002, "test-linux-x64", "completed", Optional.of("failure"))
        ));
        gateway.jobLogsMap.put(8002L, "java.lang.AssertionError in EightTest\n");

        CiEvidenceStore evidence = new CiEvidenceStore(config);
        // as in the daemon, the result processor takes the waiver decision of a finished assessment (CA.5)
        MergeGate decidingGate = new MergeGate(store, mirror, config, evidence, gateway);
        ResultProcessor decidingProcessor =
                new ResultProcessor(store, gateway, mirror, intake, prereqService, config, clock, decidingGate);
        LedgerWatcher testWatcher = new LedgerWatcher(
                store, gateway, config, clock, prereqService, ciTracker, decidingProcessor, mergeTrain, janitor, mirror,
                null, null, new CiEvidenceService(store, config, new CiEvidenceCollector(gateway, config), evidence), decidingGate);

        // Tick evaluates T15 -> queues CI_ASSESS job and suppresses T8
        testWatcher.tick();

        Job assessJob = store.activeJob(bugId, JobKind.CI_ASSESS).orElseThrow();
        assertThat(assessJob.state()).isEqualTo(JobState.QUEUED);
        assertThat(store.activeJob(bugId, JobKind.FIX)).isEmpty();
        assertThat(store.candidate(bugId).orElseThrow().status()).isEqualTo(CandidateStatus.REVIEWING);

        // While CI_ASSESS is active, T8 stays suppressed on subsequent ticks
        testWatcher.tick();
        assertThat(store.activeJob(bugId, JobKind.FIX)).isEmpty();

        // CI_ASSESS finishes with RELATED outcome (no waiver granted)
        store.run(Durability.NORMAL, w -> {
            w.transitionJob(assessJob.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(assessJob.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("""
                    {
                      "schema": "jchaos.result.v1",
                      "kind": "ci-assess",
                      "bug_id": "JDK-8000008",
                      "outcome": "RELATED",
                      "confidence": "HIGH",
                      "summary": "Caused by change",
                      "failures": [
                        {
                          "job": "test-linux-x64",
                          "verdict": "related",
                          "category": "caused-by-change",
                          "evidence": "java.lang.AssertionError in EightTest",
                          "note": "Regression"
                        }
                      ]
                    }
                    """));
        });

        // Now ci-assess is terminal and no waiver granted: T8 fires and queues FIX
        testWatcher.tick();

        Job fixJob = store.activeJob(bugId, JobKind.FIX).orElseThrow();
        assertThat(fixJob.state()).isEqualTo(JobState.QUEUED);
        assertThat(store.candidate(bugId).orElseThrow().status()).isEqualTo(CandidateStatus.FIXING);
    }

    @Test
    void theWatchCycleCancelsStaleQueuedCiAssessJobWhenHeadMoves() {
        String bugId = "JDK-8000009";
        String upstreamSha = commit(upstreamSource, "8000009: Bug nine", "2026-11-05T12:00:00Z");
        mirror.fetchUpstream();

        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, "Bug nine", upstreamSha));
            w.updateCandidate(bugId, Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.QUEUED));
        });

        watcher.tick();
        Job authorJob = store.activeJob(bugId, JobKind.AUTHOR).orElseThrow();
        String sha1 = commit(upstreamSource, "8000009: Backport nine", "2026-11-06T12:00:00Z");
        mirror.fetchUpstream();

        store.run(Durability.NORMAL, w -> {
            w.transitionJob(authorJob.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(authorJob.jobId(), JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("""
                    {
                      "schema": "jchaos.result.v1",
                      "kind": "author",
                      "bug_id": "JDK-8000009",
                      "outcome": "READY",
                      "head_sha": "%s",
                      "summary": "Ready",
                      "build": { "status": "pass" }
                    }
                    """.formatted(sha1)));
        });

        watcher.tick(); // PR open
        Candidate open = store.candidate(bugId).orElseThrow();
        int prNum = open.prNumber().getAsInt();

        // Queue a ci-assess job for sha1, run 1009
        store.run(Durability.NORMAL, w -> {
            jchaos.store.CiAssessJob.enqueue(w, "assess-stale-1", bugId, new jchaos.store.CiAssessJob.Target(prNum, sha1, 1009L));
        });

        Job queuedAssess = store.activeJob(bugId, JobKind.CI_ASSESS).orElseThrow();
        assertThat(queuedAssess.state()).isEqualTo(JobState.QUEUED);

        // Remote head moves to sha2
        String sha2 = commit(upstreamSource, "8000009: Backport nine v2", "2026-11-07T12:00:00Z");
        mirror.fetchUpstream();
        gateway.remoteBranchesMap.put(open.branch().get(), sha2);

        watcher.tick();

        // Stale job was cancelled
        Job cancelledJob = store.job("assess-stale-1").orElseThrow();
        assertThat(cancelledJob.state()).isEqualTo(JobState.CANCELLED);
        assertThat(cancelledJob.failureReason()).contains("stale target");

        List<Event> cancelEvents = store.eventsByType(EventTypes.JOB_CANCELLED, 0, 10);
        assertThat(cancelEvents).anyMatch(e -> e.jobId().filter("assess-stale-1"::equals).isPresent());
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
