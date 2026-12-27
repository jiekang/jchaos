package jchaos.gate.train;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import jchaos.config.JchaosConfig;
import jchaos.fakes.MutableClock;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.fakes.TestConfig;
import jchaos.gate.MergeGate;
import jchaos.git.GitMirrorManager;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.TriageVerdict;
import jchaos.pr.ResultProcessor;
import jchaos.store.Candidate;
import jchaos.store.CiRun;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.JobPatch;
import jchaos.store.NewCandidate;
import jchaos.store.NewJob;
import jchaos.store.SqliteStateStore;
import jchaos.watch.prereq.PrerequisiteService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MergeTrainTest {

    private static final String SHA_BASE = "0123456789abcdef0123456789abcdef01234567";
    private static final String SHA_HEAD = "1111111111111111111111111111111111111111";
    private static final Instant T0 = Instant.parse("2026-12-02T12:00:00Z");

    @TempDir
    Path home;

    private SqliteStateStore store;
    private MutableClock clock;
    private JchaosConfig config;
    private RecordingGitHubGateway gateway;
    private FakeTrainMirror mirror;
    private MergeGate mergeGate;
    private MergeTrain train;

    @BeforeEach
    void setUp() throws IOException {
        clock = new MutableClock(T0);
        store = SqliteStateStore.open(home.resolve("state.db"), clock);
        config = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.release.schedule", "2026-12-09=11.0.34",
                "jchaos.mode", "production"));

        gateway = new RecordingGitHubGateway();
        mirror = new FakeTrainMirror(home, clock);
        mergeGate = new MergeGate(store, mirror);
        PrerequisiteService prereqService = new PrerequisiteService(mirror, config);
        ResultProcessor resultProcessor = new ResultProcessor(
                store,
                gateway,
                mirror,
                new jchaos.git.IntakeRepository(new jchaos.git.DefaultProcessRunner(clock), home, new jchaos.git.MirrorLock()),
                prereqService,
                config,
                clock);

        train = new MergeTrain(
                store,
                gateway,
                mirror,
                mergeGate,
                prereqService,
                resultProcessor,
                config,
                clock);
    }

    @AfterEach
    void tearDown() {
        if (store != null) {
            store.close();
        }
    }

    @Test
    void ordersSecurityCandidatesAheadOfNonSecurity() {
        Candidate normal = new Candidate(
                "JDK-8000001",
                "Normal bug",
                SHA_BASE,
                false,
                Optional.of(TriageVerdict.ACCEPT),
                Optional.of("reason"),
                CandidateStatus.REVIEWING,
                OptionalInt.of(1),
                Optional.of("backport/JDK-8000001-normal"),
                OptionalInt.of(101),
                0,
                0,
                Optional.empty(),
                Optional.empty(),
                T0,
                T0);

        Candidate security = new Candidate(
                "JDK-8000002",
                "Security bug",
                SHA_BASE,
                true,
                Optional.of(TriageVerdict.ACCEPT),
                Optional.of("reason"),
                CandidateStatus.REVIEWING,
                OptionalInt.of(2),
                Optional.of("backport/JDK-8000002-security"),
                OptionalInt.of(102),
                0,
                0,
                Optional.empty(),
                Optional.empty(),
                T0.plusSeconds(60),
                T0.plusSeconds(60));

        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(normal.bugId(), normal.title(), SHA_BASE));
            w.updateCandidate(normal.bugId(), Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.REVIEWING).setPrNumber(101).setBranch(normal.branch().get()));

            w.insertCandidate(new NewCandidate(security.bugId(), security.title(), SHA_BASE));
            w.updateCandidate(security.bugId(), Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.REVIEWING).setPrNumber(102).setBranch(security.branch().get()).setSecurity(true));
        });

        List<Candidate> ordered = train.getOrderedTrainCandidates();
        assertThat(ordered).hasSize(2);
        assertThat(ordered.get(0).bugId()).isEqualTo("JDK-8000002");
        assertThat(ordered.get(1).bugId()).isEqualTo("JDK-8000001");
    }

    @Test
    void mergesCandidateWhenAllGatesPass() {
        String bugId = "JDK-8000005";
        Candidate cand = new Candidate(
                bugId,
                "Clean merge bug",
                SHA_BASE,
                false,
                Optional.of(TriageVerdict.ACCEPT),
                Optional.of("reason"),
                CandidateStatus.REVIEWING,
                OptionalInt.of(5),
                Optional.of("backport/JDK-8000005-clean"),
                OptionalInt.of(105),
                0,
                0,
                Optional.empty(),
                Optional.empty(),
                T0,
                T0);

        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, cand.title(), SHA_BASE));
            w.updateCandidate(bugId, Optional.empty(),
                    jchaos.store.CandidatePatch.status(CandidateStatus.REVIEWING).setPrNumber(105).setBranch(cand.branch().get()).setIssueNumber(5));
        });

        gateway.remoteBranchesMap.put(cand.branch().get(), SHA_HEAD);
        mirror.ancestors.add(SHA_BASE + "->" + SHA_HEAD);

        // Review approved
        String json = """
                {
                  "schema": "jchaos.result.v1",
                  "kind": "review",
                  "bug_id": "JDK-8000005",
                  "outcome": "APPROVE",
                  "head_sha": "1111111111111111111111111111111111111111",
                  "summary": "LGTM",
                  "adaptations": [],
                  "tests": {
                    "status": "pass",
                    "targets": ["tier1"]
                  },
                  "findings": []
                }
                """;

        store.run(Durability.NORMAL, w -> {
            w.insertJob(new NewJob("job-rev-5", bugId, JobKind.REVIEW, "fp", 1));
            w.transitionJob("job-rev-5", JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob("job-rev-5", JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson(json));

            // CI run passed
            w.upsertCiRun(new CiRun(
                    105,
                    SHA_HEAD,
                    java.util.OptionalLong.of(777L),
                    Optional.of(SHA_BASE),
                    Optional.of("completed"),
                    Optional.of("success"),
                    Optional.of("[]"),
                    T0));
        });

        boolean advanced = train.advanceTrain();
        assertThat(advanced).isTrue();

        Candidate updated = store.candidate(bugId).orElseThrow();
        assertThat(updated.status()).isEqualTo(CandidateStatus.MERGED);
        assertThat(updated.mergeCommit()).isPresent();
        assertThat(gateway.mergedPulls).contains("105");
        assertThat(gateway.deletedBranches).contains(cand.branch().get());

        assertThat(store.eventsByType(EventTypes.GATE_EVALUATED, 0, 10))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.bugId()).contains(bugId);
                    assertThat(e.detailJson().orElseThrow()).contains(
                            "\"head_sha\":\"" + SHA_HEAD + "\"",
                            "\"G1\":\"pass\"", "\"G2\":\"pass\"", "\"G3\":\"pass\"", "\"G4\":\"pass\"", "\"G5\":\"pass\"");
                });
    }

    @Test
    void gateEvaluationIsRecordedOnlyWhenItChanges() {
        String bugId = "JDK-8000009";
        String branch = "backport/JDK-8000009-gates";
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, "Gates bug", SHA_BASE));
            w.updateCandidate(bugId, Optional.empty(),
                    jchaos.store.CandidatePatch.status(CandidateStatus.REVIEWING).setPrNumber(109).setBranch(branch).setIssueNumber(9));
            insertApprovedReview(w, "job-rev-9", bugId);
        });
        gateway.remoteBranchesMap.put(branch, SHA_HEAD);
        mirror.ancestors.add(SHA_BASE + "->" + SHA_HEAD);

        // no CI run yet: G3 and G4 fail, and the same result on the next cycle is not a new event
        assertThat(train.advanceTrain()).isFalse();
        assertThat(train.advanceTrain()).isFalse();

        assertThat(store.eventsByType(EventTypes.GATE_EVALUATED, 0, 10))
                .singleElement()
                .satisfies(e -> assertThat(e.detailJson().orElseThrow())
                        .contains("\"G1\":\"pass\"", "\"G3\":\"fail\"", "\"G4\":\"fail\""));

        store.run(Durability.NORMAL, w -> w.upsertCiRun(new CiRun(
                109, SHA_HEAD, java.util.OptionalLong.of(778L), Optional.of(SHA_BASE),
                Optional.of("completed"), Optional.of("success"), Optional.of("[]"), T0)));
        train.advanceTrain();

        assertThat(store.eventsByType(EventTypes.GATE_EVALUATED, 0, 10)).hasSize(2);
    }

    @Test
    void cleanDriftUpdatesTheBranchAndRecordsBranchUpdated() {
        String bugId = "JDK-8000010";
        String branch = "backport/JDK-8000010-update";
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, "Update bug", SHA_BASE));
            w.updateCandidate(bugId, Optional.empty(),
                    jchaos.store.CandidatePatch.status(CandidateStatus.REVIEWING).setPrNumber(110).setBranch(branch).setIssueNumber(10));
            insertApprovedReview(w, "job-rev-10", bugId);
        });
        gateway.remoteBranchesMap.put(branch, SHA_HEAD);
        mirror.cleanMergeResult = true;

        assertThat(train.advanceTrain()).isTrue();

        assertThat(store.eventsByType(EventTypes.BRANCH_UPDATED, 0, 10))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.bugId()).contains(bugId);
                    assertThat(e.detailJson().orElseThrow()).contains("\"pr\":110", "\"head_sha\":\"" + SHA_HEAD + "\"");
                });
    }

    @Test
    void closesCandidateAndCancelsActiveJobsOnDriftCeilingReached() {
        String bugId = "JDK-8000006";
        Candidate cand = new Candidate(
                bugId,
                "Drift conflict bug",
                SHA_BASE,
                false,
                Optional.of(TriageVerdict.ACCEPT),
                Optional.of("reason"),
                CandidateStatus.REVIEWING,
                OptionalInt.of(6),
                Optional.of("backport/JDK-8000006-drift"),
                OptionalInt.of(106),
                0,
                0,
                Optional.empty(),
                Optional.empty(),
                T0,
                T0);

        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, cand.title(), SHA_BASE));
            w.updateCandidate(bugId, Optional.empty(),
                    jchaos.store.CandidatePatch.status(CandidateStatus.REVIEWING).setPrNumber(106).setBranch(cand.branch().get()).setIssueNumber(6));
            insertApprovedReview(w, "job-rev-6", bugId);
            // Simulate 3 previous fix jobs to hit max-fix-attempts (3)
            for (int i = 1; i <= 3; i++) {
                String jid = "fix-job-" + i;
                w.insertJob(new NewJob(jid, bugId, JobKind.FIX, "fp" + i, i));
                w.transitionJob(jid, JobState.QUEUED, JobPatch.to(JobState.FAILED).setFailureReason("failed"));
            }
            // And a currently queued fix job
            w.insertJob(new NewJob("fix-job-active", bugId, JobKind.FIX, "fp-active", 4));
        });

        gateway.remoteBranchesMap.put(cand.branch().get(), SHA_HEAD);
        // Not a clean merge to trigger merge drift conflict
        mirror.cleanMergeResult = false;
        gateway.updateBranchResults.put(106, jchaos.github.UpdateBranchResult.CONFLICT);

        boolean advanced = train.advanceTrain();
        assertThat(advanced).isTrue();

        Candidate updated = store.candidate(bugId).orElseThrow();
        assertThat(updated.status()).isEqualTo(CandidateStatus.CLOSED);
        assertThat(updated.failureReason()).contains("fix_ceiling_drift");

        Job cancelledJob = store.job("fix-job-active").orElseThrow();
        assertThat(cancelledJob.state()).isEqualTo(JobState.CANCELLED);
        assertThat(cancelledJob.failureReason()).contains("fix_ceiling_drift");

        List<Event> statusChanges = store.eventsByType(EventTypes.STATUS_CHANGED, 0, 10);
        assertThat(statusChanges).hasSize(1);
        assertThat(statusChanges.get(0).bugId()).contains(bugId);
        assertThat(statusChanges.get(0).detailJson().orElseThrow())
                .contains("\"from\":\"" + CandidateStatus.REVIEWING.wire() + "\"")
                .contains("\"to\":\"" + CandidateStatus.CLOSED.wire() + "\"")
                .contains("fix_ceiling_drift");
    }

    @Test
    void queuesFixJobOnDriftConflictAndEmitsJobQueuedAndStatusChanged() {
        String bugId = "JDK-8000007";
        String branch = "backport/JDK-8000007-drift";
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, "Drift fix bug", SHA_BASE));
            w.updateCandidate(bugId, Optional.empty(),
                    jchaos.store.CandidatePatch.status(CandidateStatus.REVIEWING).setPrNumber(107).setBranch(branch).setIssueNumber(7));
            insertApprovedReview(w, "job-rev-7", bugId);
        });

        gateway.remoteBranchesMap.put(branch, SHA_HEAD);
        mirror.cleanMergeResult = false;

        assertThat(train.advanceTrain()).isTrue();

        assertThat(store.candidate(bugId).orElseThrow().status()).isEqualTo(CandidateStatus.FIXING);
        Job fix = store.latestJob(bugId, JobKind.FIX).orElseThrow();

        List<Event> queued = store.eventsByType(EventTypes.JOB_QUEUED, 0, 10);
        assertThat(queued).hasSize(1);
        assertThat(queued.get(0).bugId()).contains(bugId);
        assertThat(queued.get(0).jobId()).contains(fix.jobId());
        assertThat(queued.get(0).detailJson().orElseThrow())
                .contains("\"kind\":\"fix\"")
                .contains("merge_drift_conflict");
        assertThat(store.eventsByType(EventTypes.STATUS_CHANGED, 0, 10)).hasSize(1);
    }

    @Test
    void unapprovedCandidateIsNotUpdatedBeforeApproval() {
        String bugId = "JDK-8000007";
        String branch = "backport/JDK-8000007-unapproved";
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, "Unapproved bug", SHA_BASE));
            w.updateCandidate(bugId, Optional.empty(),
                    jchaos.store.CandidatePatch.status(CandidateStatus.REVIEWING).setPrNumber(107).setBranch(branch).setIssueNumber(7));
        });

        // Branch does not contain the master tip: without the G1 filter this would be update-branch'ed
        gateway.remoteBranchesMap.put(branch, SHA_HEAD);
        mirror.cleanMergeResult = true;

        boolean advanced = train.advanceTrain();
        assertThat(advanced).isFalse();
    }

    @Test
    void unapprovedHeadOfQueueDoesNotBlockApprovedCandidate() {
        String blockedId = "JDK-8000008";
        String blockedBranch = "backport/JDK-8000008-unapproved";
        String approvedId = "JDK-8000009";
        String approvedBranch = "backport/JDK-8000009-approved";

        store.run(Durability.NORMAL, w -> {
            // Older, unapproved PR sits at the head of the queue
            w.insertCandidate(new NewCandidate(blockedId, "Unapproved bug", SHA_BASE));
            w.updateCandidate(blockedId, Optional.empty(),
                    jchaos.store.CandidatePatch.status(CandidateStatus.REVIEWING).setPrNumber(108).setBranch(blockedBranch).setIssueNumber(8));
        });
        clock.advance(java.time.Duration.ofMinutes(5));
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(approvedId, "Approved bug", SHA_BASE));
            w.updateCandidate(approvedId, Optional.empty(),
                    jchaos.store.CandidatePatch.status(CandidateStatus.REVIEWING).setPrNumber(109).setBranch(approvedBranch).setIssueNumber(9));
            insertApprovedReview(w, "job-rev-9", approvedId);
            w.upsertCiRun(new CiRun(
                    109,
                    SHA_HEAD,
                    java.util.OptionalLong.of(778L),
                    Optional.of(SHA_BASE),
                    Optional.of("completed"),
                    Optional.of("success"),
                    Optional.of("[]"),
                    T0));
        });

        assertThat(train.getOrderedTrainCandidates().get(0).bugId()).isEqualTo(blockedId);

        gateway.remoteBranchesMap.put(blockedBranch, SHA_HEAD);
        gateway.remoteBranchesMap.put(approvedBranch, SHA_HEAD);
        mirror.ancestors.add(SHA_BASE + "->" + SHA_HEAD);

        boolean advanced = train.advanceTrain();
        assertThat(advanced).isTrue();

        assertThat(store.candidate(approvedId).orElseThrow().status()).isEqualTo(CandidateStatus.MERGED);
        assertThat(store.candidate(blockedId).orElseThrow().status()).isEqualTo(CandidateStatus.REVIEWING);
        assertThat(gateway.mergedPulls).containsExactly("109");
    }

    @Test
    void openVersionBumpPrWaitingForCiHoldsTheTrain() throws Exception {
        String bumpBranch = "release-prep/11.0.34";
        String bumpTag = jchaos.release.Schedule.of(config.release().schedule(), config.repo().tagPrefix().orElse(""), Optional.empty())
                .entries().getFirst().tag();
        String bumpJson = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(
                new jchaos.release.ReleaseBumpRecord(jchaos.release.BumpState.OPENED, bumpBranch, 200, SHA_BASE));

        String bugId = "JDK-8000010";
        String branch = "backport/JDK-8000010-approved";
        store.run(Durability.NORMAL, w -> {
            w.putSyncState("release_bump:" + bumpTag, bumpJson);
            // An approved backport PR with green CI that would merge if the train were not held
            w.insertCandidate(new NewCandidate(bugId, "Approved bug", SHA_BASE));
            w.updateCandidate(bugId, Optional.empty(),
                    jchaos.store.CandidatePatch.status(CandidateStatus.REVIEWING).setPrNumber(110).setBranch(branch).setIssueNumber(10));
            insertApprovedReview(w, "job-rev-10", bugId);
            w.upsertCiRun(new CiRun(
                    110,
                    SHA_HEAD,
                    java.util.OptionalLong.of(779L),
                    Optional.of(SHA_BASE),
                    Optional.of("completed"),
                    Optional.of("success"),
                    Optional.of("[]"),
                    T0));
        });

        // The version-bump PR contains the master tip but has no completed CI run yet
        gateway.remoteBranchesMap.put(bumpBranch, SHA_HEAD);
        gateway.remoteBranchesMap.put(branch, SHA_HEAD);
        mirror.ancestors.add(SHA_BASE + "->" + SHA_HEAD);

        assertThat(train.advanceTrain()).isFalse();

        assertThat(gateway.mergedPulls).isEmpty();
        assertThat(store.candidate(bugId).orElseThrow().status()).isEqualTo(CandidateStatus.REVIEWING);
    }

    @Test
    void advanceTrainUsesBranchSnapshotWithoutCallingGatewayRemoteBranch() {
        String bugId = "JDK-8000015";
        String branch = "backport/JDK-8000015-snapshot";
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, "Snapshot bug", SHA_BASE));
            w.updateCandidate(bugId, Optional.empty(),
                    jchaos.store.CandidatePatch.status(CandidateStatus.REVIEWING).setPrNumber(115).setBranch(branch).setIssueNumber(15));
            insertApprovedReview(w, "job-rev-15", bugId);
            w.upsertCiRun(new CiRun(
                    115,
                    SHA_HEAD,
                    java.util.OptionalLong.of(779L),
                    Optional.of(SHA_BASE),
                    Optional.of("completed"),
                    Optional.of("success"),
                    Optional.of("[]"),
                    T0));
        });

        mirror.ancestors.add(SHA_BASE + "->" + SHA_HEAD);
        // Note: gateway.remoteBranchesMap is NOT populated for this branch, but snapshot is provided
        Map<String, String> branchSnapshot = new java.util.HashMap<>(Map.of(branch, SHA_HEAD));

        boolean advanced = train.advanceTrain(branchSnapshot);
        assertThat(advanced).isTrue();
        assertThat(store.candidate(bugId).orElseThrow().status()).isEqualTo(CandidateStatus.MERGED);
        assertThat(gateway.mergedPulls).containsExactly("115");
    }


    private static void insertApprovedReview(jchaos.store.StateWriter w, String jobId, String bugId) {
        String json = """
                {
                  "schema": "jchaos.result.v1",
                  "kind": "review",
                  "bug_id": "%s",
                  "outcome": "APPROVE",
                  "head_sha": "1111111111111111111111111111111111111111",
                  "summary": "LGTM",
                  "adaptations": [],
                  "tests": {
                    "status": "pass",
                    "targets": ["tier1"]
                  },
                  "findings": []
                }
                """.formatted(bugId);
        w.insertJob(new NewJob(jobId, bugId, JobKind.REVIEW, "fp", 1));
        w.transitionJob(jobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
        w.transitionJob(jobId, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson(json));
    }

    private static class FakeTrainMirror extends GitMirrorManager {
        final Set<String> ancestors = new java.util.HashSet<>();
        boolean cleanMergeResult = true;

        FakeTrainMirror(Path home, jchaos.fakes.MutableClock clock) {
            super(
                    home,
                    "master",
                    new GitMirrorManager.Remote("https://github.com/jiekang/jchaos.git", jchaos.git.GitCommand.Protocol.HTTPS),
                    new GitMirrorManager.Remote("https://github.com/openjdk/jdk.git", jchaos.git.GitCommand.Protocol.HTTPS),
                    Optional::empty,
                    new jchaos.git.DefaultProcessRunner(clock),
                    new jchaos.git.MirrorLock(),
                    clock);
        }

        @Override public String originBase() { return SHA_BASE; }
        @Override public Optional<String> resolve(String ref) { return Optional.of(ref); }
        @Override public boolean exists(String sha) { return true; }
        @Override public boolean isAncestor(String ancestor, String descendant) { return ancestors.contains(ancestor + "->" + descendant); }
        @Override public boolean checkCleanMerge(String headSha, String baseRef) { return cleanMergeResult; }
        @Override public List<String> parents(String sha) { return List.of(SHA_BASE); }
        @Override public boolean isEmptyCommit(String sha) { return false; }
        @Override public List<String> changedPaths(String base, String head) { return List.of(jchaos.release.bump.VersionNumbers.PATH); }
        @Override public Optional<String> showFile(String ref, String path) {
            return Optional.of("DEFAULT_VERSION_FEATURE=11\nDEFAULT_VERSION_INTERIM=0\nDEFAULT_VERSION_UPDATE=34\nDEFAULT_VERSION_DATE=2026-12-09\n");
        }
    }
}
