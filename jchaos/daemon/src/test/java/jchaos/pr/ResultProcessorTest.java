package jchaos.pr;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import jchaos.config.JchaosConfig;
import jchaos.fakes.MutableClock;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.fakes.TestConfig;
import jchaos.git.GitMirrorManager;
import jchaos.git.IntakeRepository;
import jchaos.git.MirrorManager;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.TriageVerdict;
import jchaos.store.Candidate;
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

class ResultProcessorTest {

    private static final String SHA_BASE = "0123456789abcdef0123456789abcdef01234567";
    private static final Instant T0 = Instant.parse("2026-12-02T12:00:00Z");

    @TempDir
    Path home;

    private SqliteStateStore store;
    private MutableClock clock;
    private JchaosConfig config;
    private RecordingGitHubGateway gateway;
    private MirrorManager mirror;
    private ResultProcessor processor;

    @BeforeEach
    void setUp() throws IOException {
        clock = new MutableClock(T0);
        store = SqliteStateStore.open(home.resolve("state.db"), clock);
        config = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "production",
                "jchaos.limits.max-fix-attempts", "3",
                "jchaos.limits.max-ci-retriggers", "2"));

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

        IntakeRepository intake = new IntakeRepository(new jchaos.git.DefaultProcessRunner(clock), home, new jchaos.git.MirrorLock());
        PrerequisiteService prereqService = new PrerequisiteService(mirror, config);

        processor = new ResultProcessor(
                store,
                gateway,
                mirror,
                intake,
                prereqService,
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
    void authorReadyPushesBranchAndOpensPr() {
        String bugId = "JDK-8000001";
        Candidate cand = new Candidate(
                bugId,
                "Fix foo issue",
                SHA_BASE,
                false,
                Optional.of(TriageVerdict.ACCEPT),
                Optional.of("reason"),
                CandidateStatus.AUTHORING,
                OptionalInt.of(10),
                Optional.empty(),
                OptionalInt.empty(),
                0,
                0,
                Optional.empty(),
                Optional.empty(),
                T0,
                T0);
        store.run(Durability.NORMAL, w -> w.insertCandidate(new NewCandidate(bugId, cand.title(), SHA_BASE)));
        store.run(Durability.NORMAL, w -> w.updateCandidate(bugId, Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.AUTHORING)));

        String jobId = "job-author-1";
        String json = """
                {
                  "schema": "jchaos.result.v1",
                  "kind": "author",
                  "bug_id": "JDK-8000001",
                  "outcome": "READY",
                  "head_sha": "1111111111111111111111111111111111111111",
                  "summary": "Backported cleanly",
                  "adaptations": ["adjusted import"],
                  "build": {
                    "status": "pass"
                  }
                }
                """;

        store.run(Durability.NORMAL, w -> {
            w.insertJob(new NewJob(jobId, bugId, JobKind.AUTHOR, "fp", 1));
            w.transitionJob(jobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(jobId, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson(json));
        });

        processor.processCompletedJobs();

        Candidate updated = store.candidate(bugId).orElseThrow();
        assertThat(updated.status()).isEqualTo(CandidateStatus.REVIEWING);
        assertThat(updated.prNumber()).isPresent();
        assertThat(updated.branch()).isPresent();
        assertThat(updated.branch().get()).startsWith("backport/JDK-8000001-");

        assertThat(gateway.pushedBranches).contains(updated.branch().get());
        assertThat(store.activeJob(bugId, JobKind.REVIEW)).isPresent();
    }

    @Test
    void reviewRequestChangesQueuesFixJob() {
        String bugId = "JDK-8000002";
        Candidate cand = new Candidate(
                bugId,
                "Fix bar issue",
                SHA_BASE,
                false,
                Optional.of(TriageVerdict.ACCEPT),
                Optional.of("reason"),
                CandidateStatus.REVIEWING,
                OptionalInt.of(11),
                Optional.of("backport/JDK-8000002-fix-bar"),
                OptionalInt.of(202),
                0,
                0,
                Optional.empty(),
                Optional.empty(),
                T0,
                T0);
        store.run(Durability.NORMAL, w -> w.insertCandidate(new NewCandidate(bugId, cand.title(), SHA_BASE)));
        store.run(Durability.NORMAL, w -> w.updateCandidate(bugId, Optional.empty(),
                jchaos.store.CandidatePatch.status(CandidateStatus.REVIEWING).setPrNumber(202).setBranch("backport/JDK-8000002-fix-bar")));

        String jobId = "job-review-1";
        String json = """
                {
                  "schema": "jchaos.result.v1",
                  "kind": "review",
                  "bug_id": "JDK-8000002",
                  "outcome": "REQUEST_CHANGES",
                  "summary": "Needs fix",
                  "adaptations": [],
                  "findings": [
                    {
                      "severity": "major",
                      "file": "Bar.java",
                      "note": "missing check"
                    }
                  ]
                }
                """;

        store.run(Durability.NORMAL, w -> {
            w.insertJob(new NewJob(jobId, bugId, JobKind.REVIEW, "fp", 1));
            w.transitionJob(jobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(jobId, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson(json));
        });

        processor.processCompletedJobs();

        Candidate updated = store.candidate(bugId).orElseThrow();
        assertThat(updated.status()).isEqualTo(CandidateStatus.FIXING);

        Optional<Job> fixJob = store.activeJob(bugId, JobKind.FIX);
        assertThat(fixJob).isPresent();
        assertThat(fixJob.get().attempt()).isEqualTo(1);
    }

    @Test
    void closeCandidateCancelsActiveJobs() {
        String bugId = "JDK-8000002";
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, "Another bug", SHA_BASE));
            w.updateCandidate(bugId, Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.REVIEWING)
                    .setPrNumber(102)
                    .setBranch("backport/JDK-8000002-another")
                    .setIssueNumber(12));
        });

        String reviewJobId = "job-review-1";
        String extraJobId = "job-fix-queued";
        String json = """
                {
                  "schema": "jchaos.result.v1",
                  "kind": "review",
                  "bug_id": "JDK-8000002",
                  "outcome": "REJECT",
                  "head_sha": "1111111111111111111111111111111111111111",
                  "summary": "Cannot be backported",
                  "findings": [
                    {
                      "severity": "blocker",
                      "file": "src/Main.java",
                      "note": "Cannot be backported"
                    }
                  ]
                }
                """;

        store.run(Durability.NORMAL, w -> {
            w.insertJob(new NewJob(reviewJobId, bugId, JobKind.REVIEW, "fp1", 1));
            w.transitionJob(reviewJobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(reviewJobId, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson(json));

            w.insertJob(new NewJob(extraJobId, bugId, JobKind.FIX, "fp2", 1));
        });

        processor.processCompletedJobs();

        Candidate updated = store.candidate(bugId).orElseThrow();
        assertThat(updated.status()).isEqualTo(CandidateStatus.CLOSED);

        Job cancelledJob = store.job(extraJobId).orElseThrow();
        assertThat(cancelledJob.state()).isEqualTo(JobState.CANCELLED);
        assertThat(cancelledJob.failureReason().orElse("")).contains("Review rejected");

        var events = store.eventsByType(jchaos.store.EventTypes.JOB_CANCELLED, 0, 10);
        assertThat(events).anyMatch(e -> e.jobId().filter(extraJobId::equals).isPresent());
    }

    @Test
    void recordMergedCancelsActiveJobs() {
        String bugId = "JDK-8000003";
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, "Merged bug", SHA_BASE));
            w.updateCandidate(bugId, Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.MERGING)
                    .setPrNumber(103)
                    .setBranch("backport/JDK-8000003-merged")
                    .setIssueNumber(13));
            w.insertJob(new NewJob("job-merged-queued", bugId, JobKind.FIX, "fp3", 1));
        });

        Candidate candidate = store.candidate(bugId).orElseThrow();
        processor.recordMerged(candidate, "merge-commit-sha-123");

        Candidate updated = store.candidate(bugId).orElseThrow();
        assertThat(updated.status()).isEqualTo(CandidateStatus.MERGED);

        Job cancelledJob = store.job("job-merged-queued").orElseThrow();
        assertThat(cancelledJob.state()).isEqualTo(JobState.CANCELLED);
        assertThat(cancelledJob.failureReason()).contains("merged");
    }
}
