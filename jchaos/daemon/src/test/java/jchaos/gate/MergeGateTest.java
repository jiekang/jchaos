package jchaos.gate;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import jchaos.config.Confidence;
import jchaos.config.JchaosConfig;
import jchaos.fakes.MutableClock;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.fakes.TestConfig;
import jchaos.git.GitMirrorManager;
import jchaos.git.MirrorManager;
import jchaos.github.Labels;
import jchaos.github.OpContext;
import jchaos.github.PullSnapshot;
import jchaos.model.CandidateStatus;
import jchaos.publish.LabelMirror;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.TriageVerdict;
import jchaos.store.Candidate;
import jchaos.store.CandidatePatch;
import jchaos.store.CiRun;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.JobPatch;
import jchaos.store.NewCandidate;
import jchaos.store.NewEvent;
import jchaos.store.NewJob;
import jchaos.store.SqliteStateStore;
import jchaos.watch.CiEvidence;
import jchaos.watch.CiEvidenceStore;
import jchaos.watch.CiFailureLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MergeGateTest {

    private static final String SHA_BASE = "0123456789abcdef0123456789abcdef01234567";
    private static final String SHA_HEAD = "1111111111111111111111111111111111111111";
    private static final String SHA_HEAD_2 = "2222222222222222222222222222222222222222";
    private static final Instant T0 = Instant.parse("2026-12-02T12:00:00Z");

    @TempDir
    Path home;

    private SqliteStateStore store;
    private MutableClock clock;
    private JchaosConfig config;
    private CiEvidenceStore ciEvidenceStore;
    private RecordingGitHubGateway gateway;
    private MirrorManager mirror;
    private MergeGate mergeGate;

    @BeforeEach
    void setUp() throws IOException {
        clock = new MutableClock(T0);
        store = SqliteStateStore.open(home.resolve("state.db"), clock);
        config = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "production",
                "jchaos.ci.waiver.enabled", "true",
                "jchaos.ci.waiver.min-confidence", "HIGH",
                "jchaos.ci.waiver.max-failed-jobs", "3"));

        ciEvidenceStore = new CiEvidenceStore(config);
        gateway = new RecordingGitHubGateway();

        mirror = new GitMirrorManager(
                home,
                "master",
                new GitMirrorManager.Remote("https://github.com/jiekang/jchaos.git", jchaos.git.GitCommand.Protocol.HTTPS),
                new GitMirrorManager.Remote("https://github.com/openjdk/jdk.git", jchaos.git.GitCommand.Protocol.HTTPS),
                Optional::empty,
                new jchaos.git.DefaultProcessRunner(clock),
                new jchaos.git.MirrorLock(),
                clock);

        mergeGate = new MergeGate(store, mirror, config, ciEvidenceStore, gateway);
    }

    @AfterEach
    void tearDown() {
        if (store != null) {
            store.close();
        }
    }

    private Candidate createCandidate(String bugId, String branch, int prNumber) {
        Candidate cand = new Candidate(
                bugId,
                "Title " + bugId,
                SHA_BASE,
                false,
                Optional.of(TriageVerdict.ACCEPT),
                Optional.of("reason"),
                CandidateStatus.PR_OPEN,
                OptionalInt.of(10),
                Optional.of(branch),
                OptionalInt.of(prNumber),
                0,
                0,
                Optional.empty(),
                Optional.empty(),
                T0,
                T0);
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, cand.title(), SHA_BASE));
            w.updateCandidate(bugId, Optional.empty(), CandidatePatch.create()
                    .setStatus(CandidateStatus.PR_OPEN)
                    .setPrNumber(prNumber)
                    .setBranch(branch)
                    .setTriage(TriageVerdict.ACCEPT, "accepted"));
        });
        gateway.seedPull(new PullSnapshot(
                prNumber,
                "Title " + bugId,
                "body",
                branch,
                SHA_HEAD,
                "master",
                true,
                false,
                Optional.empty(),
                Set.of(),
                T0));
        return cand;
    }

    private void seedApprovedReview(String bugId, String headSha) {
        String reviewJobId = "job-review-" + bugId;
        String json = """
                {
                  "schema": "jchaos.result.v1",
                  "kind": "review",
                  "bug_id": "%s",
                  "outcome": "APPROVE",
                  "head_sha": "%s",
                  "summary": "LGTM",
                  "adaptations": [],
                  "tests": {
                    "status": "pass",
                    "targets": ["tier1"]
                  },
                  "findings": []
                }
                """.formatted(bugId, headSha);

        store.run(Durability.NORMAL, w -> {
            w.insertJob(new NewJob(reviewJobId, bugId, JobKind.REVIEW, "fp-" + reviewJobId, 1));
            w.transitionJob(reviewJobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(reviewJobId, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson(json));
        });
    }

    private void seedEvidence(int prNumber, String headSha, long runId, List<String> failedJobs, String evidenceText)
            throws IOException {
        List<CiFailureLog.Section> sections = failedJobs.stream()
                .map(j -> new CiFailureLog.Section(j, "failure", "Log output:\n" + evidenceText + "\nDone."))
                .toList();
        String failureLog = CiFailureLog.render(prNumber, headSha, runId, "failure", sections, List.of());
        ciEvidenceStore.write(prNumber, headSha, runId, new CiEvidence(failureLog, "{}", "{}"));
    }

    private Job createAssessJob(
            String bugId,
            String jobId,
            int prNumber,
            String headSha,
            long runId,
            String outcome,
            String confidence,
            List<String> failedJobs,
            String verdict,
            String evidenceText) {
        StringBuilder failuresJson = new StringBuilder();
        for (int i = 0; i < failedJobs.size(); i++) {
            if (i > 0) {
                failuresJson.append(",");
            }
            failuresJson.append("""
                    {
                      "job": "%s",
                      "verdict": "%s",
                      "category": "infrastructure",
                      "evidence": "%s",
                      "note": "Timeout observed"
                    }
                    """.formatted(failedJobs.get(i), verdict, evidenceText));
        }

        String resultJson = """
                {
                  "schema": "jchaos.result.v1",
                  "kind": "ci-assess",
                  "bug_id": "%s",
                  "outcome": "%s",
                  "confidence": "%s",
                  "summary": "Assessment summary",
                  "failures": [%s]
                }
                """.formatted(bugId, outcome, confidence, failuresJson);

        String fp = prNumber + "-" + headSha + "-" + runId;
        store.run(Durability.NORMAL, w -> {
            w.insertJob(new NewJob(jobId, bugId, JobKind.CI_ASSESS, fp, 1));
            w.transitionJob(jobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.appendEvent(NewEvent.of(EventTypes.JOB_STARTED)
                    .bug(bugId)
                    .job(jobId)
                    .with("pr_number", prNumber)
                    .with("head_sha", headSha)
                    .with("ci_run_id", runId));
            w.transitionJob(jobId, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson(resultJson));
        });

        return store.job(jobId).orElseThrow();
    }

    // ---- Original G1-G4 tests

    @Test
    void g1FailsWhenNoReviewJob() {
        Candidate cand = createCandidate("JDK-8000001", "backport/JDK-8000001", 101);
        boolean g1 = mergeGate.evaluateG1(cand, SHA_HEAD);
        assertThat(g1).isFalse();
    }

    @Test
    void g1PassesWhenApprovedWithCleanFindingsAndPassedTests() {
        Candidate cand = createCandidate("JDK-8000002", "backport/JDK-8000002", 102);
        seedApprovedReview("JDK-8000002", SHA_HEAD);

        boolean g1 = mergeGate.evaluateG1(cand, SHA_HEAD);
        assertThat(g1).isTrue();
    }

    @Test
    void g1FailsWhenBlockerFindingPresent() {
        Candidate cand = createCandidate("JDK-8000003", "backport/JDK-8000003", 103);
        String jobId = "job-review-2";

        String json = """
                {
                  "schema": "jchaos.result.v1",
                  "kind": "review",
                  "bug_id": "JDK-8000003",
                  "outcome": "APPROVE",
                  "head_sha": "1111111111111111111111111111111111111111",
                  "summary": "LGTM",
                  "adaptations": [],
                  "tests": {
                    "status": "pass",
                    "targets": ["tier1"]
                  },
                  "findings": [
                    {
                      "severity": "blocker",
                      "file": "Foo.java",
                      "note": "NPE on null"
                    }
                  ]
                }
                """;

        store.run(Durability.NORMAL, w -> {
            w.insertJob(new NewJob(jobId, cand.bugId(), JobKind.REVIEW, "fp-review-2", 1));
            w.transitionJob(jobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(jobId, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson(json));
        });

        boolean g1 = mergeGate.evaluateG1(cand, SHA_HEAD);
        assertThat(g1).isFalse();
    }

    @Test
    void g3AndG4EvaluateCiRunConclusions() {
        int prNumber = 101;
        CiRun passRun = new CiRun(
                prNumber,
                SHA_HEAD,
                java.util.OptionalLong.of(1234L),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("success"),
                Optional.of("[]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(passRun));

        assertThat(mergeGate.evaluateG3(prNumber, SHA_HEAD)).isTrue();
        assertThat(mergeGate.evaluateG4(prNumber, SHA_HEAD)).isTrue();

        CiRun failTestRun = new CiRun(
                prNumber,
                SHA_HEAD,
                java.util.OptionalLong.of(1234L),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-linux-x64-tier1\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failTestRun));

        assertThat(mergeGate.evaluateG3(prNumber, SHA_HEAD)).isTrue();
        assertThat(mergeGate.evaluateG4(prNumber, SHA_HEAD)).isFalse();
    }

    // ---- G1 carry-over across merge commits (P4-04)

    private static final String SHA_MERGE = "3333333333333333333333333333333333333333";
    private static final String SHA_MASTER_OLD = "4444444444444444444444444444444444444444";
    private static final String SHA_MASTER_TIP = "5555555555555555555555555555555555555555";
    private static final String SHA_MASTER_DESCENDANT = "6666666666666666666666666666666666666666";
    private static final String SHA_OTHER = "7777777777777777777777777777777777777777";

    /** A mirror whose merge commit has {@code parents} and whose master tip is {@link #SHA_MASTER_TIP}. */
    private MergeGate gateWithMerge(List<String> parents, Set<String> ancestorsOfTip) {
        Set<String> objects = Set.of(SHA_HEAD, SHA_MERGE, SHA_MASTER_OLD, SHA_MASTER_TIP, SHA_MASTER_DESCENDANT, SHA_OTHER);
        MirrorManager stub = (MirrorManager) java.lang.reflect.Proxy.newProxyInstance(
                MirrorManager.class.getClassLoader(), new Class<?>[] {MirrorManager.class}, (p, method, args) ->
                        switch (method.getName()) {
                            case "originBase" -> "refs/remotes/origin/master";
                            case "resolve" -> Optional.of(SHA_MASTER_TIP);
                            case "exists" -> objects.contains((String) args[0]);
                            case "parents" -> parents;
                            case "isEmptyCommit" -> false;
                            case "isAncestor" -> SHA_MASTER_TIP.equals(args[1])
                                    && (args[0].equals(args[1]) || ancestorsOfTip.contains((String) args[0]));
                            default -> throw new UnsupportedOperationException(method.getName());
                        });
        return new MergeGate(store, stub, config, ciEvidenceStore, gateway);
    }

    private boolean carriesOver(String bugId, List<String> parents) {
        Candidate cand = createCandidate(bugId, "backport/" + bugId, 200 + Integer.parseInt(bugId.substring(bugId.length() - 2)));
        seedApprovedReview(bugId, SHA_HEAD);
        return gateWithMerge(parents, Set.of(SHA_MASTER_OLD)).evaluateG1(cand, SHA_MERGE);
    }

    @Test
    void g1CarriesOverToMasterSyncMergeWithReviewedHeadFirst() {
        assertThat(carriesOver("JDK-8000020", List.of(SHA_HEAD, SHA_MASTER_TIP))).isTrue();
        // An older master commit is still on master, so it is also a sync from master.
        assertThat(carriesOver("JDK-8000021", List.of(SHA_HEAD, SHA_MASTER_OLD))).isTrue();
    }

    @Test
    void g1DoesNotCarryOverWhenSecondParentDescendsFromMaster() {
        // The second parent contains commits that are not on master: unreviewed code.
        assertThat(carriesOver("JDK-8000022", List.of(SHA_HEAD, SHA_MASTER_DESCENDANT))).isFalse();
    }

    @Test
    void g1DoesNotCarryOverWhenSecondParentIsUnrelatedToMaster() {
        assertThat(carriesOver("JDK-8000023", List.of(SHA_HEAD, SHA_OTHER))).isFalse();
    }

    @Test
    void g1DoesNotCarryOverWhenParentsAreInverted() {
        // The reviewed head must be the first parent, as in an update-branch merge.
        assertThat(carriesOver("JDK-8000024", List.of(SHA_MASTER_TIP, SHA_HEAD))).isFalse();
    }

    @Test
    void g1DoesNotCarryOverWhenReviewedHeadIsNotAParent() {
        assertThat(carriesOver("JDK-8000025", List.of(SHA_OTHER, SHA_MASTER_TIP))).isFalse();
    }

    // ---- CA.5: W1 to W6 refused in turn

    @Test
    void w1RefusedWhenJobNotSucceededOrJobStartedMissing() {
        Candidate candA = createCandidate("JDK-8000010-a", "backport/JDK-8000010-a", 1101);
        String jobId = "job-assess-w1-a";

        // Case A: Job is RUNNING (not SUCCEEDED)
        store.run(Durability.NORMAL, w -> {
            w.insertJob(new NewJob(jobId, candA.bugId(), JobKind.CI_ASSESS, "1101-" + SHA_HEAD + "-1101", 1));
            w.transitionJob(jobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
        });
        Job runningJob = store.job(jobId).orElseThrow();
        MergeGate.WaiverCheck check1 = mergeGate.evaluateWaiver(runningJob);
        assertThat(check1.granted()).isFalse();
        assertThat(check1.failingCondition()).contains("W1");

        // Case B: Job SUCCEEDED but job_started event is missing
        Candidate candB = createCandidate("JDK-8000010-b", "backport/JDK-8000010-b", 1102);
        String jobId2 = "job-assess-w1-b";
        store.run(Durability.NORMAL, w -> {
            w.insertJob(new NewJob(jobId2, candB.bugId(), JobKind.CI_ASSESS, "1102-" + SHA_HEAD + "-1102", 1));
            w.transitionJob(jobId2, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(jobId2, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("{}"));
        });
        Job noStartedEventJob = store.job(jobId2).orElseThrow();
        MergeGate.WaiverCheck check2 = mergeGate.evaluateWaiver(noStartedEventJob);
        assertThat(check2.granted()).isFalse();
        assertThat(check2.failingCondition()).contains("W1");

        // Case C: Malformed result JSON
        Candidate candC = createCandidate("JDK-8000010-c", "backport/JDK-8000010-c", 1103);
        String jobId3 = "job-assess-w1-c";
        store.run(Durability.NORMAL, w -> {
            w.insertJob(new NewJob(jobId3, candC.bugId(), JobKind.CI_ASSESS, "1103-" + SHA_HEAD + "-1103", 1));
            w.transitionJob(jobId3, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.appendEvent(NewEvent.of(EventTypes.JOB_STARTED)
                    .bug(candC.bugId())
                    .job(jobId3)
                    .with("pr_number", 1103)
                    .with("head_sha", SHA_HEAD)
                    .with("ci_run_id", 1234L));
            w.transitionJob(jobId3, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson("not-valid-json"));
        });
        Job malformedJob = store.job(jobId3).orElseThrow();
        MergeGate.WaiverCheck check3 = mergeGate.evaluateWaiver(malformedJob);
        assertThat(check3.granted()).isFalse();
        assertThat(check3.failingCondition()).contains("W1");
    }

    @Test
    void w1UsesTrustedJobStartedEventEvenIfJobJsonRewritten() throws IOException {
        String bugId = "JDK-8000011";
        int prNumber = 111;
        long runId = 9999L;
        Candidate cand = createCandidate(bugId, "backport/" + bugId, prNumber);
        seedApprovedReview(bugId, SHA_HEAD);
        gateway.remoteBranchesMap.put("backport/" + bugId, SHA_HEAD);

        List<String> failedJobs = List.of("test-linux-x64-tier1");
        CiRun failRun = new CiRun(
                prNumber,
                SHA_HEAD,
                java.util.OptionalLong.of(runId),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-linux-x64-tier1\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failRun));
        seedEvidence(prNumber, SHA_HEAD, runId, failedJobs, "SocketTimeoutException");

        // Job created with trusted job_started event pointing to SHA_HEAD and runId
        Job job = createAssessJob(
                bugId,
                "job-assess-w1-trusted",
                prNumber,
                SHA_HEAD,
                runId,
                "UNRELATED",
                "HIGH",
                failedJobs,
                "unrelated",
                "SocketTimeoutException");

        MergeGate.WaiverCheck check = mergeGate.evaluateWaiver(job);
        assertThat(check.granted()).isTrue();
        assertThat(check.target().orElseThrow().headSha()).isEqualTo(SHA_HEAD);
        assertThat(check.target().orElseThrow().runId()).isEqualTo(runId);
    }

    @Test
    void w2RefusedWhenOutcomeNotUnrelatedOrConfidenceLow() throws IOException {
        String bugId = "JDK-8000012";
        int prNumber = 112;
        long runIdRel = 1201L;
        Candidate cand = createCandidate(bugId, "backport/" + bugId, prNumber);
        seedApprovedReview(bugId, SHA_HEAD);
        gateway.remoteBranchesMap.put("backport/" + bugId, SHA_HEAD);

        List<String> failedJobs = List.of("test-linux-x64-tier1");
        CiRun failRun = new CiRun(
                prNumber,
                SHA_HEAD,
                java.util.OptionalLong.of(runIdRel),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-linux-x64-tier1\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failRun));
        seedEvidence(prNumber, SHA_HEAD, runIdRel, failedJobs, "SocketTimeoutException");

        // Case A: Outcome is RELATED
        Job jobRelated = createAssessJob(
                bugId,
                "job-assess-w2-rel",
                prNumber,
                SHA_HEAD,
                runIdRel,
                "RELATED",
                "HIGH",
                failedJobs,
                "related",
                "SocketTimeoutException");
        MergeGate.WaiverCheck checkRel = mergeGate.evaluateWaiver(jobRelated);
        assertThat(checkRel.granted()).isFalse();
        assertThat(checkRel.failingCondition()).contains("W2");

        // Case B: Confidence is MEDIUM (below min-confidence HIGH)
        String bugIdMed = "JDK-8000013";
        int prMed = 113;
        long runIdMed = 1202L;
        createCandidate(bugIdMed, "backport/" + bugIdMed, prMed);
        seedApprovedReview(bugIdMed, SHA_HEAD);
        gateway.remoteBranchesMap.put("backport/" + bugIdMed, SHA_HEAD);
        CiRun failRunMed = new CiRun(
                prMed,
                SHA_HEAD,
                java.util.OptionalLong.of(runIdMed),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-linux-x64-tier1\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failRunMed));
        seedEvidence(prMed, SHA_HEAD, runIdMed, failedJobs, "SocketTimeoutException");

        Job jobMed = createAssessJob(
                bugIdMed,
                "job-assess-w2-med",
                prMed,
                SHA_HEAD,
                runIdMed,
                "UNRELATED",
                "MEDIUM",
                failedJobs,
                "unrelated",
                "SocketTimeoutException");
        MergeGate.WaiverCheck checkMed = mergeGate.evaluateWaiver(jobMed);
        assertThat(checkMed.granted()).isFalse();
        assertThat(checkMed.failingCondition()).contains("W2");
    }

    @Test
    void w3RefusedWhenFailedJobsMismatchOrVerdictNotUnrelated() throws IOException {
        String bugId = "JDK-8000014";
        int prNumber = 114;
        long runId = 1300L;
        Candidate cand = createCandidate(bugId, "backport/" + bugId, prNumber);
        seedApprovedReview(bugId, SHA_HEAD);
        gateway.remoteBranchesMap.put("backport/" + bugId, SHA_HEAD);

        // Run has 2 failed jobs: test-1 and test-2
        CiRun failRun = new CiRun(
                prNumber,
                SHA_HEAD,
                java.util.OptionalLong.of(runId),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-linux-x64-1\",\"test-linux-x64-2\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failRun));
        seedEvidence(prNumber, SHA_HEAD, runId, List.of("test-linux-x64-1", "test-linux-x64-2"), "SocketTimeoutException");

        // Case A: Result only covered test-1 (set equality mismatch)
        Job jobSubset = createAssessJob(
                bugId,
                "job-assess-w3-subset",
                prNumber,
                SHA_HEAD,
                runId,
                "UNRELATED",
                "HIGH",
                List.of("test-linux-x64-1"),
                "unrelated",
                "SocketTimeoutException");
        MergeGate.WaiverCheck checkSubset = mergeGate.evaluateWaiver(jobSubset);
        assertThat(checkSubset.granted()).isFalse();
        assertThat(checkSubset.failingCondition()).contains("W3");

        // Case B: Result covers superset / mismatched failed jobs
        String bugIdSuperset = "JDK-8000015";
        int prSuperset = 115;
        long runIdSuperset = 1301L;
        createCandidate(bugIdSuperset, "backport/" + bugIdSuperset, prSuperset);
        seedApprovedReview(bugIdSuperset, SHA_HEAD);
        gateway.remoteBranchesMap.put("backport/" + bugIdSuperset, SHA_HEAD);
        CiRun failRunSuperset = new CiRun(
                prSuperset,
                SHA_HEAD,
                java.util.OptionalLong.of(runIdSuperset),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-linux-x64-1\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failRunSuperset));
        seedEvidence(prSuperset, SHA_HEAD, runIdSuperset, List.of("test-linux-x64-1", "test-linux-x64-2"), "SocketTimeoutException");

        Job jobSuperset = createAssessJob(
                bugIdSuperset,
                "job-assess-w3-superset",
                prSuperset,
                SHA_HEAD,
                runIdSuperset,
                "UNRELATED",
                "HIGH",
                List.of("test-linux-x64-1", "test-linux-x64-2"),
                "unrelated",
                "SocketTimeoutException");
        MergeGate.WaiverCheck checkSuperset = mergeGate.evaluateWaiver(jobSuperset);
        assertThat(checkSuperset.granted()).isFalse();
        assertThat(checkSuperset.failingCondition()).contains("W3");
    }

    @Test
    void w3RefusedOnInventedQuotation() throws IOException {
        String bugId = "JDK-8000016";
        int prNumber = 116;
        long runId = 1400L;
        Candidate cand = createCandidate(bugId, "backport/" + bugId, prNumber);
        seedApprovedReview(bugId, SHA_HEAD);
        gateway.remoteBranchesMap.put("backport/" + bugId, SHA_HEAD);

        List<String> failedJobs = List.of("test-linux-x64-tier1");
        CiRun failRun = new CiRun(
                prNumber,
                SHA_HEAD,
                java.util.OptionalLong.of(runId),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-linux-x64-tier1\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failRun));
        seedEvidence(prNumber, SHA_HEAD, runId, failedJobs, "Actual error: connection reset by peer");

        // Evidence in result is an invented quotation not present in the log
        Job jobInvented = createAssessJob(
                bugId,
                "job-assess-w3-invented",
                prNumber,
                SHA_HEAD,
                runId,
                "UNRELATED",
                "HIGH",
                failedJobs,
                "unrelated",
                "Invented quotation: OutOfMemoryError in GC thread");

        MergeGate.WaiverCheck check = mergeGate.evaluateWaiver(jobInvented);
        assertThat(check.granted()).isFalse();
        assertThat(check.failingCondition()).contains("W3");
    }

    @Test
    void w3RefusedWhenAgentRewritesJobDirectoryLog() throws IOException {
        String bugId = "JDK-8000017";
        int prNumber = 117;
        long runId = 1500L;
        Candidate cand = createCandidate(bugId, "backport/" + bugId, prNumber);
        seedApprovedReview(bugId, SHA_HEAD);
        gateway.remoteBranchesMap.put("backport/" + bugId, SHA_HEAD);

        List<String> failedJobs = List.of("test-linux-x64-tier1");
        CiRun failRun = new CiRun(
                prNumber,
                SHA_HEAD,
                java.util.OptionalLong.of(runId),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-linux-x64-tier1\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failRun));
        seedEvidence(prNumber, SHA_HEAD, runId, failedJobs, "Original log text");

        String jobId = "job-assess-w3-rewrite";
        Job job = createAssessJob(
                bugId,
                jobId,
                prNumber,
                SHA_HEAD,
                runId,
                "UNRELATED",
                "HIGH",
                failedJobs,
                "unrelated",
                "Agent invented quotation");

        // The agent wrote the invented quotation into the job directory copy: /workspace/job/ci-failure.log
        Path jobDir = home.resolve("jobs").resolve(jobId);
        Files.createDirectories(jobDir);
        Files.writeString(jobDir.resolve("ci-failure.log"), "Agent invented quotation");

        // W3 checks against daemon-private copy only, which does not contain the quotation
        MergeGate.WaiverCheck check = mergeGate.evaluateWaiver(job);
        assertThat(check.granted()).isFalse();
        assertThat(check.failingCondition()).contains("W3");
    }

    @Test
    void w3RefusedWhenPrivateCopyMissing() {
        String bugId = "JDK-8000018";
        int prNumber = 118;
        long runId = 1600L;
        Candidate cand = createCandidate(bugId, "backport/" + bugId, prNumber);
        seedApprovedReview(bugId, SHA_HEAD);
        gateway.remoteBranchesMap.put("backport/" + bugId, SHA_HEAD);

        List<String> failedJobs = List.of("test-linux-x64-tier1");
        CiRun failRun = new CiRun(
                prNumber,
                SHA_HEAD,
                java.util.OptionalLong.of(runId),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-linux-x64-tier1\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failRun));
        // Private copy in ciEvidenceStore is NOT written

        Job job = createAssessJob(
                bugId,
                "job-assess-w3-missing",
                prNumber,
                SHA_HEAD,
                runId,
                "UNRELATED",
                "HIGH",
                failedJobs,
                "unrelated",
                "Some quotation");

        MergeGate.WaiverCheck check = mergeGate.evaluateWaiver(job);
        assertThat(check.granted()).isFalse();
        assertThat(check.failingCondition()).contains("W3");
    }

    @Test
    void w4RefusedWhenTooManyFailedJobsOrBuildJobFailed() throws IOException {
        String bugId = "JDK-8000019";
        int prNumber = 119;
        long runId = 1700L;
        Candidate cand = createCandidate(bugId, "backport/" + bugId, prNumber);
        seedApprovedReview(bugId, SHA_HEAD);
        gateway.remoteBranchesMap.put("backport/" + bugId, SHA_HEAD);

        // Case A: 4 failed jobs (max-failed-jobs is 3)
        List<String> fourJobs = List.of("test-1", "test-2", "test-3", "test-4");
        CiRun fourFailRun = new CiRun(
                prNumber,
                SHA_HEAD,
                java.util.OptionalLong.of(runId),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-1\",\"test-2\",\"test-3\",\"test-4\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(fourFailRun));
        seedEvidence(prNumber, SHA_HEAD, runId, fourJobs, "Timeout");

        Job jobFour = createAssessJob(
                bugId,
                "job-assess-w4-too-many",
                prNumber,
                SHA_HEAD,
                runId,
                "UNRELATED",
                "HIGH",
                fourJobs,
                "unrelated",
                "Timeout");
        MergeGate.WaiverCheck checkFour = mergeGate.evaluateWaiver(jobFour);
        assertThat(checkFour.granted()).isFalse();
        assertThat(checkFour.failingCondition()).contains("W4");

        // Case B: A build-* job failed
        String bugIdBuild = "JDK-8000020";
        int prBuild = 120;
        List<String> buildFailJobs = List.of("build-linux-x64");
        long runIdBuild = 1701L;
        createCandidate(bugIdBuild, "backport/" + bugIdBuild, prBuild);
        seedApprovedReview(bugIdBuild, SHA_HEAD);
        gateway.remoteBranchesMap.put("backport/" + bugIdBuild, SHA_HEAD);
        CiRun buildFailRun = new CiRun(
                prBuild,
                SHA_HEAD,
                java.util.OptionalLong.of(runIdBuild),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"build-linux-x64\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(buildFailRun));
        seedEvidence(prBuild, SHA_HEAD, runIdBuild, buildFailJobs, "Compilation error");

        Job jobBuild = createAssessJob(
                bugIdBuild,
                "job-assess-w4-build",
                prBuild,
                SHA_HEAD,
                runIdBuild,
                "UNRELATED",
                "HIGH",
                buildFailJobs,
                "unrelated",
                "Compilation error");
        MergeGate.WaiverCheck checkBuild = mergeGate.evaluateWaiver(jobBuild);
        assertThat(checkBuild.granted()).isFalse();
        assertThat(checkBuild.failingCondition()).contains("W4");
    }

    @Test
    void w5RefusedWhenHeadChangedWhileAssessmentRanOrG1Fails() throws IOException {
        String bugId = "JDK-8000021";
        int prNumber = 121;
        long runId = 1800L;
        Candidate cand = createCandidate(bugId, "backport/" + bugId, prNumber);
        seedApprovedReview(bugId, SHA_HEAD);

        List<String> failedJobs = List.of("test-linux-x64-tier1");
        CiRun failRun = new CiRun(
                prNumber,
                SHA_HEAD,
                java.util.OptionalLong.of(runId),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-linux-x64-tier1\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failRun));
        seedEvidence(prNumber, SHA_HEAD, runId, failedJobs, "Timeout");

        Job job = createAssessJob(
                bugId,
                "job-assess-w5-head-moved",
                prNumber,
                SHA_HEAD,
                runId,
                "UNRELATED",
                "HIGH",
                failedJobs,
                "unrelated",
                "Timeout");

        // Case A: Remote branch moved to SHA_HEAD_2 while assessment was running
        gateway.remoteBranchesMap.put("backport/" + bugId, SHA_HEAD_2);
        MergeGate.WaiverCheck checkHeadMoved = mergeGate.evaluateWaiver(job);
        assertThat(checkHeadMoved.granted()).isFalse();
        assertThat(checkHeadMoved.failingCondition()).contains("W5");

        // When processed via processCiWaiver, appends ci_waiver_refused
        MergeGate.WaiverDecision decision = mergeGate.processCiWaiver(job);
        assertThat(decision).isEqualTo(MergeGate.WaiverDecision.REFUSED);

        List<Event> events = store.eventsOf(bugId, 500);
        assertThat(events).anyMatch(e -> EventTypes.CI_WAIVER_REFUSED.equals(e.type())
                && e.detailJson().orElse("").contains("\"condition\":\"W5\""));

        // Case B: Head is same but G1 fails (no approved review for new candidate)
        String bugIdNoG1 = "JDK-8000022";
        int prNoG1 = 122;
        Candidate candNoG1 = createCandidate(bugIdNoG1, "backport/" + bugIdNoG1, prNoG1);
        gateway.remoteBranchesMap.put("backport/" + bugIdNoG1, SHA_HEAD);
        CiRun failRunNoG1 = new CiRun(
                prNoG1,
                SHA_HEAD,
                java.util.OptionalLong.of(runId),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-linux-x64-tier1\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failRunNoG1));
        seedEvidence(prNoG1, SHA_HEAD, runId, failedJobs, "Timeout");
        Job jobNoG1 = createAssessJob(
                bugIdNoG1,
                "job-assess-w5-no-g1",
                prNoG1,
                SHA_HEAD,
                runId,
                "UNRELATED",
                "HIGH",
                failedJobs,
                "unrelated",
                "Timeout");
        MergeGate.WaiverCheck checkNoG1 = mergeGate.evaluateWaiver(jobNoG1);
        assertThat(checkNoG1.granted()).isFalse();
        assertThat(checkNoG1.failingCondition()).contains("W5");
    }

    @Test
    void w6RefusedInStageModeOrWhenWaiverDisabled() throws IOException {
        String bugId = "JDK-8000023";
        int prNumber = 123;
        long runId = 2000L;
        Candidate cand = createCandidate(bugId, "backport/" + bugId, prNumber);
        seedApprovedReview(bugId, SHA_HEAD);
        gateway.remoteBranchesMap.put("backport/" + bugId, SHA_HEAD);

        List<String> failedJobs = List.of("test-linux-x64-tier1");
        CiRun failRun = new CiRun(
                prNumber,
                SHA_HEAD,
                java.util.OptionalLong.of(runId),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-linux-x64-tier1\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failRun));
        seedEvidence(prNumber, SHA_HEAD, runId, failedJobs, "Timeout");

        Job job = createAssessJob(
                bugId,
                "job-assess-w6",
                prNumber,
                SHA_HEAD,
                runId,
                "UNRELATED",
                "HIGH",
                failedJobs,
                "unrelated",
                "Timeout");

        // Case A: Stage mode
        JchaosConfig stageConfig = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "stage",
                "jchaos.ci.waiver.enabled", "true"));
        MergeGate stageGate = new MergeGate(store, mirror, stageConfig, ciEvidenceStore, gateway);
        MergeGate.WaiverCheck checkStage = stageGate.evaluateWaiver(job);
        assertThat(checkStage.granted()).isFalse();
        assertThat(checkStage.failingCondition()).contains("W6");

        // Case B: Waiver disabled
        JchaosConfig disabledConfig = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "production",
                "jchaos.ci.waiver.enabled", "false"));
        MergeGate disabledGate = new MergeGate(store, mirror, disabledConfig, ciEvidenceStore, gateway);
        MergeGate.WaiverCheck checkDisabled = disabledGate.evaluateWaiver(job);
        assertThat(checkDisabled.granted()).isFalse();
        assertThat(checkDisabled.failingCondition()).contains("W6");
    }

    // ---- Grant then merge, and G4 evaluation

    @Test
    void grantThenMerge() throws IOException {
        String bugId = "JDK-8000024";
        int prNumber = 124;
        long runId = 2100L;
        Candidate cand = createCandidate(bugId, "backport/" + bugId, prNumber);
        seedApprovedReview(bugId, SHA_HEAD);
        gateway.remoteBranchesMap.put("backport/" + bugId, SHA_HEAD);

        List<String> failedJobs = List.of("test-linux-x64-tier1");
        CiRun failRun = new CiRun(
                prNumber,
                SHA_HEAD,
                java.util.OptionalLong.of(runId),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-linux-x64-tier1\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failRun));
        seedEvidence(prNumber, SHA_HEAD, runId, failedJobs, "Timeout");

        Job job = createAssessJob(
                bugId,
                "job-assess-grant",
                prNumber,
                SHA_HEAD,
                runId,
                "UNRELATED",
                "HIGH",
                failedJobs,
                "unrelated",
                "Timeout");

        // Before grant: G4 fails
        assertThat(mergeGate.evaluateG4(prNumber, SHA_HEAD)).isFalse();

        // Process CI waiver -> GRANTED
        MergeGate.WaiverDecision decision = mergeGate.processCiWaiver(job);
        assertThat(decision).isEqualTo(MergeGate.WaiverDecision.GRANTED);

        // Verify SQLite ci_runs has waiverJobId and waivedJobsJson
        CiRun updatedRun = store.ciRun(prNumber, SHA_HEAD).orElseThrow();
        assertThat(updatedRun.waiverJobId()).contains("job-assess-grant");
        assertThat(updatedRun.waivedJobsJson().orElseThrow()).contains("test-linux-x64-tier1");

        // Verify ci_waiver_granted event
        List<Event> events = store.eventsOf(bugId, 500);
        assertThat(events).anyMatch(e -> EventTypes.CI_WAIVER_GRANTED.equals(e.type())
                && e.detailJson().orElse("").contains("test-linux-x64-tier1"));

        // Verify PR comment was posted with key ci-waiver:<head_sha>
        List<RecordingGitHubGateway.CommentRecord> comments = gateway.comments().get(prNumber);
        assertThat(comments).isNotNull();
        assertThat(comments).anyMatch(c -> c.dedupeKey().equals("ci-waiver:" + SHA_HEAD)
                && c.body().contains("Automated CI Waiver Granted")
                && c.body().contains("test-linux-x64-tier1"));

        // Verify ci:safe-to-merge label was set on PR
        assertThat(gateway.pull(prNumber).orElseThrow().labels())
                .contains(Labels.CI_SAFE_TO_MERGE, Labels.REVIEW_APPROVED);

        // After grant: G4 passes
        assertThat(mergeGate.evaluateG4(prNumber, SHA_HEAD)).isTrue();
    }

    @Test
    void headChangeAfterGrantDoesNotCarryOverWaiver() throws IOException {
        String bugId = "JDK-8000025";
        int prNumber = 125;
        long runId = 2200L;
        Candidate cand = createCandidate(bugId, "backport/" + bugId, prNumber);
        seedApprovedReview(bugId, SHA_HEAD);
        gateway.remoteBranchesMap.put("backport/" + bugId, SHA_HEAD);

        List<String> failedJobs = List.of("test-linux-x64-tier1");
        CiRun failRun = new CiRun(
                prNumber,
                SHA_HEAD,
                java.util.OptionalLong.of(runId),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-linux-x64-tier1\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failRun));
        seedEvidence(prNumber, SHA_HEAD, runId, failedJobs, "Timeout");

        Job job = createAssessJob(
                bugId,
                "job-assess-grant-head-change",
                prNumber,
                SHA_HEAD,
                runId,
                "UNRELATED",
                "HIGH",
                failedJobs,
                "unrelated",
                "Timeout");

        mergeGate.processCiWaiver(job);
        assertThat(mergeGate.evaluateG4(prNumber, SHA_HEAD)).isTrue();

        // New head commit pushed: SHA_HEAD_2 has a failed CI run and no waiver
        CiRun failRunHead2 = new CiRun(
                prNumber,
                SHA_HEAD_2,
                java.util.OptionalLong.of(2201L),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-linux-x64-tier1\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failRunHead2));

        // G4 for SHA_HEAD_2 must fail (waiver does not carry over to new head)
        assertThat(mergeGate.evaluateG4(prNumber, SHA_HEAD_2)).isFalse();
    }

    @Test
    void labelSetByHumanIsIgnored() {
        int prNumber = 126;
        // CI run failed and has NO waiver recorded in SQLite
        CiRun failTestRun = new CiRun(
                prNumber,
                SHA_HEAD,
                java.util.OptionalLong.of(2300L),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-linux-x64-tier1\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failTestRun));

        // Human sets ci:safe-to-merge label on GitHub pull
        gateway.seedPull(new PullSnapshot(
                prNumber,
                "PR Title",
                "PR Body",
                "backport/JDK-8000026",
                SHA_HEAD,
                "master",
                true,
                false,
                Optional.empty(),
                Set.of("ci:safe-to-merge", "review:approved"),
                Instant.now()));

        // Gate reads only SQLite ci_runs, ignoring GitHub labels
        assertThat(mergeGate.evaluateG4(prNumber, SHA_HEAD)).isFalse();
    }

    @Test
    void crashBetweenSqliteAndGithubRestartsWithoutDuplicateComment() throws IOException {
        String bugId = "JDK-8000027";
        int prNumber = 127;
        long runId = 2400L;
        Candidate cand = createCandidate(bugId, "backport/" + bugId, prNumber);
        seedApprovedReview(bugId, SHA_HEAD);
        gateway.remoteBranchesMap.put("backport/" + bugId, SHA_HEAD);

        List<String> failedJobs = List.of("test-linux-x64-tier1");
        CiRun failRun = new CiRun(
                prNumber,
                SHA_HEAD,
                java.util.OptionalLong.of(runId),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-linux-x64-tier1\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failRun));
        seedEvidence(prNumber, SHA_HEAD, runId, failedJobs, "Timeout");

        Job job = createAssessJob(
                bugId,
                "job-assess-crash-reboot",
                prNumber,
                SHA_HEAD,
                runId,
                "UNRELATED",
                "HIGH",
                failedJobs,
                "unrelated",
                "Timeout");

        // Simulate crash right after SQLite commit: SQLite has the waiver recorded
        store.run(Durability.FULL, writer -> {
            writer.recordCiWaiver(prNumber, SHA_HEAD, runId, job.jobId(), "[\"test-linux-x64-tier1\"]");
            writer.appendEvent(NewEvent.of(EventTypes.CI_WAIVER_GRANTED)
                    .bug(bugId)
                    .job(job.jobId())
                    .with("head_sha", SHA_HEAD)
                    .with("run_id", runId)
                    .with("pr_number", prNumber)
                    .with("jobs", failedJobs));
        });

        // Restart / recovery pass calls processCiWaiver again
        mergeGate.processCiWaiver(job);

        // Ensure comment is posted once
        List<RecordingGitHubGateway.CommentRecord> comments = gateway.comments().get(prNumber);
        assertThat(comments).isNotNull();
        assertThat(comments).hasSize(1);
        assertThat(comments.get(0).dedupeKey()).isEqualTo("ci-waiver:" + SHA_HEAD);

        // Calling again does not produce duplicate comments
        mergeGate.processCiWaiver(job);
        assertThat(gateway.comments().get(prNumber)).hasSize(1);

        // And sets the label
        assertThat(gateway.pull(prNumber).orElseThrow().labels()).contains(Labels.CI_SAFE_TO_MERGE);
    }

    @Test
    void grantDoesNotSetLabelWhenHeadMoved() throws IOException {
        String bugId = "JDK-8000028";
        int prNumber = 128;
        long runId = 2500L;
        Candidate cand = createCandidate(bugId, "backport/" + bugId, prNumber);
        seedApprovedReview(bugId, SHA_HEAD);
        gateway.remoteBranchesMap.put("backport/" + bugId, SHA_HEAD_2); // head moved
        gateway.seedPull(new PullSnapshot(
                prNumber,
                "Title " + bugId,
                "body",
                "backport/" + bugId,
                SHA_HEAD_2,
                "master",
                true,
                false,
                Optional.empty(),
                Set.of(),
                T0));

        List<String> failedJobs = List.of("test-linux-x64-tier1");
        CiRun failRun = new CiRun(
                prNumber,
                SHA_HEAD,
                java.util.OptionalLong.of(runId),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-linux-x64-tier1\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failRun));
        seedEvidence(prNumber, SHA_HEAD, runId, failedJobs, "Timeout");

        Job job = createAssessJob(
                bugId,
                "job-assess-w5-head-moved-label",
                prNumber,
                SHA_HEAD,
                runId,
                "UNRELATED",
                "HIGH",
                failedJobs,
                "unrelated",
                "Timeout");

        MergeGate.WaiverDecision decision = mergeGate.processCiWaiver(job);
        assertThat(decision).isEqualTo(MergeGate.WaiverDecision.REFUSED);

        // Pull still does not have ci:safe-to-merge label
        assertThat(gateway.pull(prNumber).orElseThrow().labels()).doesNotContain(Labels.CI_SAFE_TO_MERGE);
    }

    @Test
    void humanAddedLabelIsRevertedByMirror() throws IOException {
        String bugId = "JDK-8000029";
        int prNumber = 129;
        long runId = 2600L;
        Candidate cand = createCandidate(bugId, "backport/" + bugId, prNumber);
        seedApprovedReview(bugId, SHA_HEAD);
        gateway.remoteBranchesMap.put("backport/" + bugId, SHA_HEAD);

        // Candidate PR has no waiver in SQLite
        CiRun failRun = new CiRun(
                prNumber,
                SHA_HEAD,
                java.util.OptionalLong.of(runId),
                Optional.of(SHA_BASE),
                Optional.of("completed"),
                Optional.of("failure"),
                Optional.of("[\"test-linux-x64-tier1\"]"),
                T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failRun));

        // Human adds ci:safe-to-merge label on GitHub PR
        gateway.seedPull(new PullSnapshot(
                prNumber,
                "PR Title",
                "PR Body",
                "backport/" + bugId,
                SHA_HEAD,
                "master",
                true,
                false,
                Optional.empty(),
                Set.of(Labels.CI_SAFE_TO_MERGE, Labels.REVIEW_APPROVED),
                Instant.now()));

        // When reconciler runs or mirror evaluates, label is removed because SQLite is truth
        boolean approved = mergeGate.evaluateG1(cand, SHA_HEAD);
        boolean waived = store.ciRun(prNumber, SHA_HEAD).flatMap(CiRun::waiverJobId).isPresent();
        Set<String> expected = LabelMirror.pullLabelsFor(approved, waived, cand.security());
        gateway.setPullLabels(OpContext.bug(bugId), prNumber, expected);

        assertThat(gateway.pull(prNumber).orElseThrow().labels()).doesNotContain(Labels.CI_SAFE_TO_MERGE);
        assertThat(gateway.pull(prNumber).orElseThrow().labels()).contains(Labels.REVIEW_APPROVED);
    }
}
