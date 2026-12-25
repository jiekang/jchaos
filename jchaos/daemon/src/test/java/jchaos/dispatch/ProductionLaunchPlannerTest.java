package jchaos.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import jchaos.config.JchaosConfig;
import jchaos.fakes.MutableClock;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.fakes.TestConfig;
import jchaos.git.GitIdentity;
import jchaos.git.MirrorManager;
import jchaos.git.WorktreeBase;
import jchaos.github.WorkflowJob;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.pr.ResultProcessor;
import jchaos.release.ReleaseState;
import jchaos.result.JobInput;
import jchaos.store.Candidate;
import jchaos.store.CandidatePatch;
import jchaos.store.CiRun;
import jchaos.store.Durability;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.JobPatch;
import jchaos.store.NewCandidate;
import jchaos.store.NewEvent;
import jchaos.store.NewJob;
import jchaos.store.SqliteStateStore;
import jchaos.store.SyncKeys;
import jchaos.supervisor.LaunchRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link ProductionLaunchPlanner} on a real SQLite store, with a stub mirror and a recording GitHub gateway. */
class ProductionLaunchPlannerTest {

    private static final Instant T0 = Instant.parse("2026-12-02T12:00:00Z");
    private static final String BUG = "JDK-8000001";
    private static final String UPSTREAM = "0123456789abcdef0123456789abcdef01234567";
    private static final String TIP = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String HEAD = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String BRANCH = "backport/JDK-8000001-fix-foo-issue";
    private static final int PR = 42;

    @TempDir
    Path home;

    private SqliteStateStore store;
    private JchaosConfig config;
    private RecordingGitHubGateway gateway;
    private StubMirror mirror;
    private ResultProcessor results;
    private jchaos.watch.CiEvidenceStore evidence;
    private ProductionLaunchPlanner planner;
    private int jobs;

    /** The reads of {@link MirrorManager} that the planner uses; every other call fails the test. */
    private static final class StubMirror {
        final Map<String, String> refs = new HashMap<>();
        final Set<String> objects = new HashSet<>();
        boolean tipInHead = true;
        boolean cleanMerge = true;

        MirrorManager proxy() {
            return (MirrorManager) Proxy.newProxyInstance(
                    MirrorManager.class.getClassLoader(), new Class<?>[] {MirrorManager.class}, (p, method, args) ->
                            switch (method.getName()) {
                                case "originBase" -> "refs/remotes/origin/master";
                                case "resolve" -> Optional.ofNullable(refs.get((String) args[0]));
                                case "exists" -> objects.contains((String) args[0]);
                                case "isAncestor" -> tipInHead;
                                case "checkCleanMerge" -> cleanMerge;
                                default -> throw new UnsupportedOperationException(method.getName());
                            });
        }
    }

    @BeforeEach
    void setUp() {
        MutableClock clock = new MutableClock(T0);
        store = SqliteStateStore.open(home.resolve("state.db"), clock);
        config = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.limits.max-ci-retriggers", "2"));
        gateway = new RecordingGitHubGateway();
        mirror = new StubMirror();
        mirror.refs.put("refs/remotes/origin/master", TIP);
        mirror.objects.addAll(List.of(TIP, HEAD));
        results = new ResultProcessor(store, gateway, mirror.proxy(), null, null, config, clock);
        evidence = new jchaos.watch.CiEvidenceStore(config);
        planner = new ProductionLaunchPlanner(config, store, gateway, mirror.proxy(), results, evidence, 8);
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    // ---- triage

    @Test
    void triageIsPlannedByTheDefaultPlanner() {
        Candidate candidate = candidate(false);
        Job job = queued(JobKind.TRIAGE);

        LaunchRequest request = planner.plan(job, Optional.of(candidate)).orElseThrow();

        assertThat(request.input().kind()).isEqualTo(JobKind.TRIAGE);
        assertThat(request.base()).isEqualTo(new WorktreeBase.BaseTip());
    }

    // ---- author

    @Test
    void authorStartsAtTheBaseTipOnTheCandidateBranch() {
        Candidate candidate = candidate(false);
        Job job = queued(JobKind.AUTHOR);

        LaunchRequest request = planner.plan(job, Optional.of(candidate)).orElseThrow();

        assertThat(request.base()).isEqualTo(new WorktreeBase.BaseTip());
        assertThat(request.files()).isEmpty();
        JobInput input = request.input();
        assertThat(input.kind()).isEqualTo(JobKind.AUTHOR);
        assertThat(input.jobId()).isEqualTo(job.jobId());
        assertThat(input.upstreamCommit()).isEqualTo(UPSTREAM);
        assertThat(input.branch()).contains(results.branchFor(candidate)).get().asString().startsWith("backport/" + BUG + "-");
        assertThat(input.baseSha()).contains(TIP);
        assertThat(input.headSha()).isEmpty();
        assertThat(input.buildJobs()).isPositive();
        assertThat(input.timeoutMin()).isPositive();
    }

    @Test
    void authorWaitsWhileTheBaseBranchIsNotInTheMirror() {
        Candidate candidate = candidate(false);
        mirror.refs.clear();

        assertThat(planner.plan(queued(JobKind.AUTHOR), Optional.of(candidate))).isEmpty();
    }

    @Test
    void agentJobsWithoutACandidateAreNotPlanned() {
        assertThat(planner.plan(queued(JobKind.AUTHOR), Optional.empty())).isEmpty();
        assertThat(planner.plan(queued(JobKind.REVIEW), Optional.empty())).isEmpty();
        assertThat(planner.plan(queued(JobKind.FIX), Optional.empty())).isEmpty();
    }

    // ---- review

    @Test
    void reviewIsDetachedAtTheHeadItWasQueuedFor() {
        Candidate candidate = candidateWithPr();
        finished(JobKind.AUTHOR, T0.plusSeconds(10), readyResult("author", "[\"test/jdk/Foo.java\"]"));
        Job review = queued(JobKind.REVIEW);
        queuedEvent(review, HEAD);
        gateway.remoteBranchesMap.put(BRANCH, "cccccccccccccccccccccccccccccccccccccccc");

        LaunchRequest request = planner.plan(review, Optional.of(candidate)).orElseThrow();

        assertThat(request.base()).isEqualTo(new WorktreeBase.Detached(HEAD));
        JobInput input = request.input();
        assertThat(input.branch()).contains(BRANCH);
        assertThat(input.baseSha()).contains(TIP);
        assertThat(input.headSha()).contains(HEAD);
        assertThat(input.prNumber()).hasValue(PR);
        assertThat(input.testTargets()).contains(List.of("test/jdk/Foo.java"));
    }

    @Test
    void reviewFallsBackToTheHeadOfThePrBranch() {
        Candidate candidate = candidateWithPr();
        Job review = queued(JobKind.REVIEW);
        gateway.remoteBranchesMap.put(BRANCH, HEAD);

        LaunchRequest request = planner.plan(review, Optional.of(candidate)).orElseThrow();

        assertThat(request.base()).isEqualTo(new WorktreeBase.Detached(HEAD));
        assertThat(request.input().testTargets()).contains(List.of());
    }

    @Test
    void reviewTestTargetsComeFromTheNewestReadyAuthorOrFix() {
        Candidate candidate = candidateWithPr();
        finished(JobKind.AUTHOR, T0.plusSeconds(10), readyResult("author", "[\"old\"]"));
        finished(JobKind.FIX, T0.plusSeconds(20), readyResult("fix", "[\"new\"]"));
        Job review = queued(JobKind.REVIEW);
        queuedEvent(review, HEAD);

        LaunchRequest request = planner.plan(review, Optional.of(candidate)).orElseThrow();

        assertThat(request.input().testTargets()).contains(List.of("new"));
    }

    @Test
    void reviewWaitsForAPrAndAHead() {
        Job review = queued(JobKind.REVIEW);
        assertThat(planner.plan(review, Optional.of(candidate(false)))).isEmpty();

        store.run(Durability.NORMAL, w -> w.updateCandidate(
                BUG, Optional.empty(), CandidatePatch.create().setBranch(BRANCH).setPrNumber(PR)));
        Candidate withPr = store.candidate(BUG).orElseThrow();
        assertThat(planner.plan(review, Optional.of(withPr))).isEmpty();
    }

    @Test
    void triageCarriesNoIdentity() {
        GitIdentity bot = GitIdentity.forBot("jchaos-app", 42L);
        ProductionLaunchPlanner botPlanner =
                new ProductionLaunchPlanner(config, store, gateway, mirror.proxy(), results, evidence, 8, () -> bot);

        assertThat(botPlanner.plan(queued(JobKind.TRIAGE), Optional.of(candidate(false))).orElseThrow().input().gitIdentity())
                .isEmpty();
    }

    @Test
    void authorCarriesTheIdentityOfTheProvider() {
        GitIdentity bot = GitIdentity.forBot("jchaos-app", 42L);
        ProductionLaunchPlanner botPlanner =
                new ProductionLaunchPlanner(config, store, gateway, mirror.proxy(), results, evidence, 8, () -> bot);

        assertThat(botPlanner.plan(queued(JobKind.AUTHOR), Optional.of(candidate(false))).orElseThrow().input().gitIdentity())
                .contains(bot);
    }

    @Test
    void authorCarriesJchaosByDefault() {
        assertThat(planner.plan(queued(JobKind.AUTHOR), Optional.of(candidate(false))).orElseThrow().input().gitIdentity())
                .contains(GitIdentity.DEFAULT);
    }

    // ---- fix

    @Test
    void fixCarriesTheReviewThatAskedForChanges() {
        Candidate candidate = candidateWithPr();
        Job review = finished(JobKind.REVIEW, T0.plusSeconds(10), requestChangesResult());
        gateway.remoteBranchesMap.put(BRANCH, HEAD);

        LaunchRequest request = planner.plan(queued(JobKind.FIX), Optional.of(candidate)).orElseThrow();

        String file = "review-" + review.jobId() + ".md";
        assertThat(request.base()).isEqualTo(new WorktreeBase.Detached(HEAD));
        assertThat(request.files()).containsOnlyKeys(file);
        assertThat(request.files().get(file)).contains("REQUEST_CHANGES").contains("missing check");
        JobInput input = request.input();
        assertThat(input.branch()).contains(BRANCH);
        assertThat(input.baseSha()).contains(HEAD);
        assertThat(input.headSha()).contains(HEAD);
        assertThat(input.prNumber()).hasValue(PR);
        assertThat(input.ciRetriggersLeft()).hasValue(2);
        assertThat(input.feedback()).contains(List.of(new JobInput.Feedback("review", file)));
    }

    @Test
    void fixCarriesTheIdentityOfTheProvider() {
        GitIdentity bot = GitIdentity.forBot("jchaos-app", 42L);
        ProductionLaunchPlanner botPlanner =
                new ProductionLaunchPlanner(config, store, gateway, mirror.proxy(), results, evidence, 8, () -> bot);
        finished(JobKind.REVIEW, T0.plusSeconds(10), requestChangesResult());
        gateway.remoteBranchesMap.put(BRANCH, HEAD);

        LaunchRequest request = botPlanner.plan(queued(JobKind.FIX), Optional.of(candidateWithPr())).orElseThrow();

        assertThat(request.input().gitIdentity()).contains(bot);
    }

    @Test
    void fixIgnoresAReviewThatALaterFixAnswered() {
        Candidate candidate = candidateWithPr();
        finished(JobKind.REVIEW, T0.plusSeconds(10), requestChangesResult());
        finished(JobKind.FIX, T0.plusSeconds(20), readyResult("fix", "[]"));
        gateway.remoteBranchesMap.put(BRANCH, HEAD);

        assertThat(planner.plan(queued(JobKind.FIX), Optional.of(candidate))).isEmpty();
    }

    @Test
    void fixIgnoresAReviewThatApproved() {
        Candidate candidate = candidateWithPr();
        finished(JobKind.REVIEW, T0.plusSeconds(10), result("review", "APPROVE"));
        gateway.remoteBranchesMap.put(BRANCH, HEAD);

        assertThat(planner.plan(queued(JobKind.FIX), Optional.of(candidate))).isEmpty();
    }

    @Test
    void fixCarriesTheLogsOfFailedCiJobs() {
        Candidate candidate = candidateWithPr();
        gateway.remoteBranchesMap.put(BRANCH, HEAD);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(new CiRun(
                PR, HEAD, OptionalLong.of(77), Optional.empty(), Optional.of("completed"), Optional.of("failure"),
                Optional.empty(), T0)));
        gateway.workflowJobsMap.put(77L, List.of(
                new WorkflowJob(1, "build-linux", "completed", Optional.of("success")),
                new WorkflowJob(2, "test-linux", "completed", Optional.of("failure")),
                new WorkflowJob(3, "test-windows", "completed", Optional.of("skipped")),
                new WorkflowJob(4, "test-macos", "in_progress", Optional.empty())));
        gateway.jobLogsMap.put(2L, "FAILED: Foo.java");

        LaunchRequest request = planner.plan(queued(JobKind.FIX), Optional.of(candidate)).orElseThrow();

        assertThat(request.files()).containsOnlyKeys("ci-failure.log");
        assertThat(request.files().get("ci-failure.log"))
                .contains("CI run 77", "PR #" + PR, "test-linux (failure)", "FAILED: Foo.java")
                .doesNotContain("build-linux", "test-windows", "test-macos");
        assertThat(request.input().feedback()).contains(List.of(new JobInput.Feedback("ci", "ci-failure.log")));
    }

    @Test
    void fixIgnoresASuccessfulOrUnfinishedCiRun() {
        Candidate candidate = candidateWithPr();
        gateway.remoteBranchesMap.put(BRANCH, HEAD);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(new CiRun(
                PR, HEAD, OptionalLong.of(77), Optional.empty(), Optional.of("completed"), Optional.of("success"),
                Optional.empty(), T0)));
        Job fix = queued(JobKind.FIX);
        assertThat(planner.plan(fix, Optional.of(candidate))).isEmpty();

        store.run(Durability.NORMAL, w -> w.upsertCiRun(new CiRun(
                PR, HEAD, OptionalLong.of(77), Optional.empty(), Optional.of("in_progress"), Optional.empty(),
                Optional.empty(), T0)));
        assertThat(planner.plan(fix, Optional.of(candidate))).isEmpty();
    }

    @Test
    void fixOfAMergeConflictStartsFromTheBaseTipToMergeIn() {
        Candidate candidate = candidateWithPr();
        gateway.remoteBranchesMap.put(BRANCH, HEAD);
        mirror.tipInHead = false;
        mirror.cleanMerge = false;

        LaunchRequest request = planner.plan(queued(JobKind.FIX), Optional.of(candidate)).orElseThrow();

        assertThat(request.files()).containsOnlyKeys("conflict.txt");
        assertThat(request.files().get("conflict.txt")).contains(TIP);
        assertThat(request.input().baseSha()).contains(TIP);
        assertThat(request.input().headSha()).contains(HEAD);
        assertThat(request.input().feedback()).contains(List.of(new JobInput.Feedback("conflict", "conflict.txt")));
    }

    @Test
    void fixIsNotAConflictWhenTheBaseMovedButMergesCleanly() {
        Candidate candidate = candidateWithPr();
        gateway.remoteBranchesMap.put(BRANCH, HEAD);
        mirror.tipInHead = false;
        mirror.cleanMerge = true;

        assertThat(planner.plan(queued(JobKind.FIX), Optional.of(candidate))).isEmpty();
    }

    @Test
    void fixLeavesNoCiRetriggersWhenTheyAreUsedUp() {
        Candidate candidate = candidateWithPr();
        store.run(Durability.NORMAL, w -> w.updateCandidate(BUG, Optional.empty(), CandidatePatch.create().setCiRetriggers(5)));
        candidate = store.candidate(BUG).orElseThrow();
        finished(JobKind.REVIEW, T0.plusSeconds(10), requestChangesResult());
        gateway.remoteBranchesMap.put(BRANCH, HEAD);

        LaunchRequest request = planner.plan(queued(JobKind.FIX), Optional.of(candidate)).orElseThrow();

        assertThat(request.input().ciRetriggersLeft()).hasValue(0);
    }

    @Test
    void fixWaitsForAPrAndABranchOnOrigin() {
        finished(JobKind.REVIEW, T0.plusSeconds(10), requestChangesResult());
        Job fix = queued(JobKind.FIX);
        Candidate noPr = candidate(false);
        assertThat(planner.plan(fix, Optional.of(noPr))).isEmpty();

        store.run(Durability.NORMAL, w -> w.updateCandidate(
                BUG, Optional.empty(), CandidatePatch.create().setBranch(BRANCH).setPrNumber(PR)));
        Candidate withPr = store.candidate(BUG).orElseThrow();
        assertThat(planner.plan(fix, Optional.of(withPr))).isEmpty();
    }

    @Test
    void fixReceivesCiAssessmentFeedbackWhenAssessmentCompletedWithoutWaiver() throws Exception {
        Candidate candidate = candidateWithPr();
        gateway.remoteBranchesMap.put(BRANCH, HEAD);
        failedRun(RUN);
        String assessResult = """
                {
                  "schema": "jchaos.result.v1",
                  "kind": "ci-assess",
                  "bug_id": "%s",
                  "outcome": "RELATED",
                  "confidence": "HIGH",
                  "summary": "Fix broke tier1 tests",
                  "failures": [
                    {
                      "job": "test (linux-x64)",
                      "verdict": "related",
                      "category": "caused-by-change",
                      "evidence": "the failure log",
                      "note": "Regression in test"
                    }
                  ]
                }
                """.formatted(BUG);
        Job assessJob = queuedCiAssess(PR, HEAD, RUN);
        store.run(Durability.NORMAL, w -> {
            w.transitionJob(assessJob.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.appendEvent(NewEvent.of(EventTypes.JOB_STARTED)
                    .bug(BUG)
                    .job(assessJob.jobId())
                    .with("pr_number", PR)
                    .with("head_sha", HEAD)
                    .with("ci_run_id", RUN));
            w.transitionJob(
                    assessJob.jobId(),
                    JobState.RUNNING,
                    JobPatch.to(JobState.SUCCEEDED).setResultJson(assessResult).setFinishedAt(T0.plusSeconds(10)));
        });

        LaunchRequest request = planner.plan(queued(JobKind.FIX), Optional.of(candidate)).orElseThrow();

        assertThat(request.files()).containsKey("ci-assessment.md");
        assertThat(request.files().get("ci-assessment.md")).contains("Fix broke tier1 tests");
        assertThat(request.input().feedback().orElseThrow())
                .contains(new JobInput.Feedback("ci-assessment", "ci-assessment.md"));
    }

    // ---- ci-assess

    private static final long RUN = 987654321L;
    private static final jchaos.watch.CiEvidence EVIDENCE =
            new jchaos.watch.CiEvidence("the failure log", "{\"run\":1}", "{\"history\":[]}");

    /** The recorded failed run and its private evidence, which the sweep and the collector leave for the job. */
    private void failedRun(long runId) throws java.io.IOException {
        store.run(Durability.NORMAL, w -> w.upsertCiRun(new CiRun(
                PR, HEAD, OptionalLong.of(runId), Optional.empty(), Optional.of("completed"), Optional.of("failure"),
                Optional.of("[\"test (linux-x64)\"]"), T0)));
        evidence.write(PR, HEAD, runId, EVIDENCE);
    }

    private Job queuedCiAssess(int pr, String head, long runId) {
        String jobId = "job-" + (++jobs);
        store.run(Durability.NORMAL, w -> w.insertJob(
                jchaos.store.CiAssessJob.newJob(jobId, BUG, new jchaos.store.CiAssessJob.Target(pr, head, runId))));
        return store.job(jobId).orElseThrow();
    }

    @Test
    void ciAssessIsDetachedAtThePrHeadWithThePrivateEvidence() throws Exception {
        Candidate candidate = candidateWithPr();
        failedRun(RUN);
        Job job = queuedCiAssess(PR, HEAD, RUN);
        gateway.remoteBranchesMap.put(BRANCH, "cccccccccccccccccccccccccccccccccccccccc");

        LaunchRequest request = planner.plan(job, Optional.of(candidate)).orElseThrow();

        assertThat(request.base()).isEqualTo(new WorktreeBase.Detached(HEAD));
        assertThat(request.release()).isEmpty();
        assertThat(request.files()).isEqualTo(evidence.launchFiles(PR, HEAD, RUN).orElseThrow());
        assertThat(request.files()).containsOnlyKeys("ci-failure.log", "ci-run.json", "ci-history.json");
        assertThat(request.files().get("ci-failure.log")).isEqualTo("the failure log");
        JobInput input = request.input();
        assertThat(input.kind()).isEqualTo(JobKind.CI_ASSESS);
        assertThat(input.jobId()).isEqualTo(job.jobId());
        assertThat(input.branch()).contains(BRANCH);
        assertThat(input.baseSha()).contains(TIP);
        assertThat(input.headSha()).contains(HEAD);
        assertThat(input.prNumber()).hasValue(PR);
        assertThat(input.ciRunId()).hasValue(RUN);
        assertThat(input.upstreamCommit()).isEqualTo(UPSTREAM);
        assertThat(input.feedback())
                .contains(List.of(
                        new JobInput.Feedback("ci", "ci-failure.log"),
                        new JobInput.Feedback("ci", "ci-run.json"),
                        new JobInput.Feedback("ci", "ci-history.json")));
        assertThat(jchaos.result.JobContract.validateJob(input.toJson())).isEmpty();
        assertThat(input.toJson()).doesNotContain("build_jobs");
    }

    @Test
    void ciAssessTakesTheHeadFromTheJobAndNotFromTheBranchOnOrigin() throws Exception {
        Candidate candidate = candidateWithPr();
        failedRun(RUN);
        gateway.remoteBranchesMap.put(BRANCH, HEAD);
        Job job = queuedCiAssess(PR, HEAD, RUN);

        assertThat(planner.plan(job, Optional.of(candidate)).orElseThrow().base())
                .isEqualTo(new WorktreeBase.Detached(HEAD));
    }

    @Test
    void ciAssessWaitsForThePrivateEvidence() throws Exception {
        Candidate candidate = candidateWithPr();
        failedRun(RUN);
        Job job = queuedCiAssess(PR, HEAD, RUN);
        java.nio.file.Files.delete(evidence.directory(PR, HEAD, RUN).resolve("ci-history.json"));

        assertThat(planner.plan(job, Optional.of(candidate))).isEmpty();
    }

    @Test
    void ciAssessWaitsWhenTheRecordedRunIsAnotherOne() throws Exception {
        Candidate candidate = candidateWithPr();
        failedRun(RUN + 1);
        evidence.write(PR, HEAD, RUN, EVIDENCE);
        Job job = queuedCiAssess(PR, HEAD, RUN);

        assertThat(planner.plan(job, Optional.of(candidate))).isEmpty();
    }

    @Test
    void ciAssessWaitsWithoutARecordedRun() throws Exception {
        Candidate candidate = candidateWithPr();
        evidence.write(PR, HEAD, RUN, EVIDENCE);

        assertThat(planner.plan(queuedCiAssess(PR, HEAD, RUN), Optional.of(candidate))).isEmpty();
    }

    @Test
    void ciAssessWaitsWhenThePrIsNotTheCandidates() throws Exception {
        Candidate candidate = candidateWithPr();
        failedRun(RUN);
        Job job = queuedCiAssess(PR + 1, HEAD, RUN);

        assertThat(planner.plan(job, Optional.of(candidate))).isEmpty();
    }

    @Test
    void ciAssessWaitsForAPrAndTheBaseBranch() throws Exception {
        failedRun(RUN);
        Job job = queuedCiAssess(PR, HEAD, RUN);
        assertThat(planner.plan(job, Optional.of(candidate(false)))).isEmpty();
        assertThat(planner.plan(job, Optional.empty())).isEmpty();

        store.run(Durability.NORMAL, w -> w.updateCandidate(
                BUG, Optional.empty(), CandidatePatch.create().setBranch(BRANCH).setPrNumber(PR)));
        Candidate withPr = store.candidate(BUG).orElseThrow();
        mirror.refs.clear();
        assertThat(planner.plan(job, Optional.of(withPr))).isEmpty();
    }

    @Test
    void ciAssessWithAForeignFingerprintIsNotPlanned() throws Exception {
        Candidate candidate = candidateWithPr();
        failedRun(RUN);
        String jobId = "job-foreign";
        store.run(Durability.NORMAL, w -> w.insertJob(new NewJob(jobId, BUG, JobKind.CI_ASSESS, "fp-" + jobId)));

        assertThat(planner.plan(store.job(jobId).orElseThrow(), Optional.of(candidate))).isEmpty();
    }

    // ---- release

    @Test
    void releaseIsDetachedAtTheRecordedReleaseBranchCommit() {
        String tag = "jdk-11.0.34-ga";
        putRelease(tag, ReleaseState.CUT, TIP);
        Job job = queued(tag, JobKind.RELEASE);

        LaunchRequest request = planner.plan(job, Optional.empty()).orElseThrow();

        assertThat(request.base()).isEqualTo(new WorktreeBase.Detached(TIP));
        assertThat(request.files()).isEmpty();
        assertThat(request.release()).contains(new LaunchRequest.ReleaseVersion("11.0.34", "2027-01-19"));
        assertThat(request.input().kind()).isEqualTo(JobKind.RELEASE);
        assertThat(request.input().bugId()).isEqualTo(tag);
        assertThat(request.input().jobId()).isEqualTo(job.jobId());
    }

    @Test
    void releaseIsPlannedWhileVerifying() {
        String tag = "jdk-11.0.34-ga";
        putRelease(tag, ReleaseState.VERIFYING, TIP);

        assertThat(planner.plan(queued(tag, JobKind.RELEASE), Optional.empty())).isPresent();
    }

    @Test
    void releaseWaitsForARecordInProgress() {
        String tag = "jdk-11.0.34-ga";
        Job job = queued(tag, JobKind.RELEASE);
        assertThat(planner.plan(job, Optional.empty())).isEmpty();

        putRelease(tag, ReleaseState.TAGGED, TIP);
        assertThat(planner.plan(job, Optional.empty())).isEmpty();
    }

    @Test
    void releaseOfATagNotOnTheScheduleIsNotPlanned() {
        String tag = "jdk-11.0.99-ga";
        putRelease(tag, ReleaseState.CUT, TIP);

        assertThat(planner.plan(queued(tag, JobKind.RELEASE), Optional.empty())).isEmpty();
    }

    @Test
    void releaseWithAnUnreadableRecordIsNotPlanned() {
        String tag = "jdk-11.0.34-ga";
        store.run(Durability.NORMAL, w -> w.putSyncState(SyncKeys.release(tag), "not json"));

        assertThat(planner.plan(queued(tag, JobKind.RELEASE), Optional.empty())).isEmpty();
    }

    @Test
    void plannerRefusesJobsOfTerminalCandidates() {
        for (jchaos.model.CandidateStatus terminal : List.of(
                jchaos.model.CandidateStatus.CLOSED,
                jchaos.model.CandidateStatus.FAILED,
                jchaos.model.CandidateStatus.EXCLUDED,
                jchaos.model.CandidateStatus.MERGED)) {
            String bugId = "JDK-999900" + terminal.ordinal();
            store.run(Durability.NORMAL, w -> {
                w.insertCandidate(new NewCandidate(bugId, "Fix test", UPSTREAM));
                w.updateCandidate(bugId, Optional.empty(), CandidatePatch.status(terminal));
            });
            Candidate candidate = store.candidate(bugId).orElseThrow();
            for (JobKind kind : List.of(JobKind.TRIAGE, JobKind.AUTHOR, JobKind.REVIEW, JobKind.FIX, JobKind.CI_ASSESS)) {
                Job job = queued(bugId, kind);
                assertThat(planner.plan(job, Optional.of(candidate))).isEmpty();
            }
        }
    }

    // ---- fixtures

    private Candidate candidate(boolean withPr) {
        store.run(Durability.NORMAL, w -> w.insertCandidate(new NewCandidate(BUG, "Fix foo issue", UPSTREAM)));
        if (withPr) {
            store.run(Durability.NORMAL, w -> w.updateCandidate(
                    BUG, Optional.empty(), CandidatePatch.create().setBranch(BRANCH).setPrNumber(PR)));
        }
        return store.candidate(BUG).orElseThrow();
    }

    private Candidate candidateWithPr() {
        return candidate(true);
    }

    private Job queued(JobKind kind) {
        return queued(BUG, kind);
    }

    private Job queued(String bugId, JobKind kind) {
        String jobId = "job-" + (++jobs);
        store.run(Durability.NORMAL, w -> w.insertJob(new NewJob(jobId, bugId, kind, "fp-" + jobId)));
        return store.jobsOf(bugId).stream().filter(j -> j.jobId().equals(jobId)).findFirst().orElseThrow();
    }

    private Job finished(JobKind kind, Instant at, String resultJson) {
        Job job = queued(kind);
        store.run(Durability.NORMAL, w -> {
            w.transitionJob(job.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(
                    job.jobId(),
                    JobState.RUNNING,
                    JobPatch.to(JobState.SUCCEEDED).setResultJson(resultJson).setFinishedAt(at));
        });
        return job;
    }

    private void queuedEvent(Job job, String headSha) {
        store.appendEvent(NewEvent.of(EventTypes.JOB_QUEUED).bug(job.bugId()).job(job.jobId()).with("head_sha", headSha));
    }

    private void putRelease(String tag, ReleaseState state, String baseSha) {
        String json = "{\"state\":\"" + state.wire() + "\",\"release_branch\":\"release/" + tag + "-aaaaaaa\",\"base_sha\":\""
                + baseSha + "\"}";
        store.run(Durability.NORMAL, w -> w.putSyncState(SyncKeys.release(tag), json));
    }

    private static String result(String kind, String outcome) {
        return """
                {"schema": "jchaos.result.v1", "kind": "%s", "bug_id": "%s", "outcome": "%s",
                 "summary": "done", "adaptations": []}
                """.formatted(kind, BUG, outcome);
    }

    private static String readyResult(String kind, String targets) {
        return """
                {"schema": "jchaos.result.v1", "kind": "%s", "bug_id": "%s", "outcome": "READY",
                 "head_sha": "%s", "summary": "done", "adaptations": [],
                 "build": {"status": "pass"}, "tests": {"status": "pass", "targets": %s}}
                """.formatted(kind, BUG, HEAD, targets);
    }

    private static String requestChangesResult() {
        return """
                {"schema": "jchaos.result.v1", "kind": "review", "bug_id": "%s", "outcome": "REQUEST_CHANGES",
                 "summary": "Needs fix", "adaptations": [],
                 "findings": [{"severity": "major", "file": "Bar.java", "note": "missing check"}]}
                """.formatted(BUG);
    }
}
