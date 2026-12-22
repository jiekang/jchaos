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
    }
}
