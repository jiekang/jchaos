package jchaos.gate;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import jchaos.config.JchaosConfig;
import jchaos.fakes.MutableClock;
import jchaos.fakes.TestConfig;
import jchaos.git.GitMirrorManager;
import jchaos.git.MirrorManager;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.TriageVerdict;
import jchaos.store.Candidate;
import jchaos.store.CiRun;
import jchaos.store.Durability;
import jchaos.store.JobPatch;
import jchaos.store.NewCandidate;
import jchaos.store.NewJob;
import jchaos.store.SqliteStateStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MergeGateTest {

    private static final String SHA_BASE = "0123456789abcdef0123456789abcdef01234567";
    private static final String SHA_HEAD = "1111111111111111111111111111111111111111";
    private static final Instant T0 = Instant.parse("2026-12-02T12:00:00Z");

    @TempDir
    Path home;

    private SqliteStateStore store;
    private MutableClock clock;
    private JchaosConfig config;
    private MergeGate mergeGate;

    @BeforeEach
    void setUp() throws IOException {
        clock = new MutableClock(T0);
        store = SqliteStateStore.open(home.resolve("state.db"), clock);
        config = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "production"));

        MirrorManager mirror = new GitMirrorManager(
                home,
                "master",
                new GitMirrorManager.Remote("https://github.com/jiekang/jchaos.git", jchaos.git.GitCommand.Protocol.HTTPS),
                new GitMirrorManager.Remote("https://github.com/openjdk/jdk.git", jchaos.git.GitCommand.Protocol.HTTPS),
                Optional::empty,
                new jchaos.git.DefaultProcessRunner(clock),
                new jchaos.git.MirrorLock(),
                clock);

        mergeGate = new MergeGate(store, mirror);
    }

    @AfterEach
    void tearDown() {
        if (store != null) {
            store.close();
        }
    }

    private Candidate createCandidate(String bugId) {
        Candidate cand = new Candidate(
                bugId,
                "Title " + bugId,
                SHA_BASE,
                false,
                Optional.of(TriageVerdict.ACCEPT),
                Optional.of("reason"),
                CandidateStatus.REVIEWING,
                OptionalInt.of(10),
                Optional.of("backport/" + bugId + "-fix"),
                OptionalInt.of(101),
                0,
                0,
                Optional.empty(),
                Optional.empty(),
                T0,
                T0);
        store.run(Durability.NORMAL, w -> w.insertCandidate(new NewCandidate(bugId, cand.title(), SHA_BASE)));
        return cand;
    }

    @Test
    void g1FailsWhenNoReviewJob() {
        Candidate cand = createCandidate("JDK-8000001");
        boolean g1 = mergeGate.evaluateG1(cand, SHA_HEAD);
        assertThat(g1).isFalse();
    }

    @Test
    void g1PassesWhenApprovedWithCleanFindingsAndPassedTests() {
        Candidate cand = createCandidate("JDK-8000002");
        String jobId = "job-review-1";

        String json = """
                {
                  "schema": "jchaos.result.v1",
                  "kind": "review",
                  "bug_id": "JDK-8000002",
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
                      "severity": "minor",
                      "file": "Foo.java",
                      "note": "style"
                    }
                  ]
                }
                """;

        store.run(Durability.NORMAL, w -> {
            w.insertJob(new NewJob(jobId, cand.bugId(), JobKind.REVIEW, "fp", 1));
            w.transitionJob(jobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(jobId, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson(json));
        });

        boolean g1 = mergeGate.evaluateG1(cand, SHA_HEAD);
        assertThat(g1).isTrue();
    }

    @Test
    void g1FailsWhenBlockerFindingPresent() {
        Candidate cand = createCandidate("JDK-8000003");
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
            w.insertJob(new NewJob(jobId, cand.bugId(), JobKind.REVIEW, "fp", 1));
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
}
