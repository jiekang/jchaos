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
                "Fix foo issue @alice #12",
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
        store.run(Durability.NORMAL, w -> w.updateCandidate(bugId, Optional.empty(),
                jchaos.store.CandidatePatch.status(CandidateStatus.AUTHORING).setIssueNumber(10)));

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
        // the PR title is built by Templates.backportPrTitle: mentions and issue references are neutralised (P4-11)
        assertThat(gateway.pulls().get(updated.prNumber().getAsInt()).title())
                .isEqualTo("Backport JDK-8000001: Fix foo issue @\u200Balice #\u200B12");
        // the PR body links the candidate issue with the standard GitHub closing keyword
        assertThat(gateway.pulls().get(updated.prNumber().getAsInt()).body()).startsWith("Closes #10\n\n");

        java.util.List<jchaos.store.Event> opened = store.eventsByType(jchaos.store.EventTypes.PR_OPENED, 0, 10);
        assertThat(opened).hasSize(1);
        assertThat(opened.get(0).bugId()).contains(bugId);
        assertThat(opened.get(0).jobId()).contains(jobId);
        assertThat(opened.get(0).detailJson().orElseThrow())
                .contains("\"pr\":" + updated.prNumber().getAsInt())
                .contains("\"branch\":\"" + updated.branch().get() + "\"")
                .contains("\"head_sha\":\"1111111111111111111111111111111111111111\"");

        assertThat(store.eventsByType(jchaos.store.EventTypes.BRANCH_PUSHED, 0, 10))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.bugId()).contains(bugId);
                    assertThat(e.jobId()).contains(jobId);
                    assertThat(e.detailJson().orElseThrow())
                            .contains("\"pr\":" + updated.prNumber().getAsInt())
                            .contains("\"branch\":\"" + updated.branch().get() + "\"")
                            .contains("\"head_sha\":\"1111111111111111111111111111111111111111\"");
                });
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

        java.util.List<jchaos.store.Event> queued = store.eventsByType(jchaos.store.EventTypes.JOB_QUEUED, 0, 10);
        assertThat(queued).hasSize(1);
        assertThat(queued.get(0).bugId()).contains(bugId);
        assertThat(queued.get(0).jobId()).contains(fixJob.get().jobId());
        assertThat(queued.get(0).detailJson().orElseThrow()).contains("\"kind\":\"fix\"");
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

        var closed = store.eventsByType(jchaos.store.EventTypes.PR_CLOSED, 0, 10);
        assertThat(closed).hasSize(1);
        assertThat(closed.get(0).bugId()).contains(bugId);
        assertThat(closed.get(0).detailJson().orElseThrow())
                .contains("\"pr\":102")
                .contains("Review rejected");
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

    @Test
    void fixCannotBackportWithPrerequisitesClearsBranchAndPrSoAuthorIsRetriggered() {
        String bugId = "JDK-8000004";
        String prereqId = "JDK-8000005";
        String branch = "backport/JDK-8000004-needs-prereq";
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, "Needs prereq", SHA_BASE));
            w.updateCandidate(bugId, Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.FIXING)
                    .setPrNumber(104)
                    .setBranch(branch)
                    .setIssueNumber(14));
        });

        // The fix job reports that the backport needs a prerequisite that is not merged yet
        PrerequisiteService blockedOnPrereq = new PrerequisiteService(mirror, config) {
            @Override
            public jchaos.watch.prereq.PrerequisiteResolution resolvePrerequisites(
                    jchaos.store.StateWriter writer,
                    String dependentBugId,
                    java.util.List<jchaos.result.JobResult.Prerequisite> reported,
                    boolean dependentSecurity) {
                writer.insertCandidate(new NewCandidate(prereqId, "Prereq", SHA_BASE));
                writer.updateCandidate(prereqId, Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.MERGING));
                var edge = new jchaos.store.CandidatePrerequisite(dependentBugId, prereqId, SHA_BASE);
                writer.addPrerequisite(edge);
                return jchaos.watch.prereq.PrerequisiteResolution.blocked(java.util.List.of(edge));
            }
        };
        ResultProcessor blockingProcessor = new ResultProcessor(
                store, gateway, mirror,
                new IntakeRepository(new jchaos.git.DefaultProcessRunner(clock), home, new jchaos.git.MirrorLock()),
                blockedOnPrereq, config, clock);

        String jobId = "job-fix-1";
        String json = """
                {
                  "schema": "jchaos.result.v1",
                  "kind": "fix",
                  "bug_id": "JDK-8000004",
                  "outcome": "CANNOT_BACKPORT",
                  "summary": "Needs JDK-8000005",
                  "prerequisites": [{"bug_id": "JDK-8000005", "commit": "0123456789abcdef0123456789abcdef01234567"}]
                }
                """;
        store.run(Durability.NORMAL, w -> {
            w.insertJob(new NewJob(jobId, bugId, JobKind.FIX, "fp", 1));
            w.transitionJob(jobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(jobId, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson(json));
        });

        blockingProcessor.processCandidate(store.candidate(bugId).orElseThrow());

        Candidate blocked = store.candidate(bugId).orElseThrow();
        assertThat(blocked.status()).isEqualTo(CandidateStatus.BLOCKED);
        assertThat(blocked.branch()).isEmpty();
        assertThat(blocked.prNumber()).isEmpty();
        assertThat(gateway.deletedBranches).containsExactly(branch);

        // The prerequisite merges: the dependent is promoted and T2 creates a fresh author job
        blockingProcessor.recordMerged(store.candidate(prereqId).orElseThrow(), "merge-commit-sha-456");

        store.run(Durability.NORMAL, w -> {
            Candidate promoted = w.candidate(bugId).orElseThrow();
            assertThat(promoted.status()).isEqualTo(CandidateStatus.QUEUED);
            Optional<NewJob> author = jchaos.watch.triggers.T2AuthorTrigger.evaluate(
                    "job-author-2", promoted, w.prerequisitesOf(bugId), w::candidate, 1);
            assertThat(author).isPresent();
        });
    }

    @Test
    void fixCiUnrelatedPushesRetriggerCommitAndEmitsCiRetrigger() {
        String bugId = "JDK-8000006";
        String branch = "backport/JDK-8000006-flaky";
        String retriggerSha = "2222222222222222222222222222222222222222";
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, "Flaky CI", SHA_BASE));
            w.updateCandidate(bugId, Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.FIXING)
                    .setPrNumber(106)
                    .setBranch(branch)
                    .setIssueNumber(16));
        });
        gateway.remoteBranchesMap.put(branch, "1111111111111111111111111111111111111111");

        MirrorManager retriggerMirror = new GitMirrorManager(
                home,
                "master",
                new GitMirrorManager.Remote("https://github.com/jiekang/jchaos.git", jchaos.git.GitCommand.Protocol.HTTPS),
                new GitMirrorManager.Remote("https://github.com/openjdk/jdk.git", jchaos.git.GitCommand.Protocol.HTTPS),
                Optional::empty,
                new jchaos.git.DefaultProcessRunner(clock),
                new jchaos.git.MirrorLock(),
                clock) {
            @Override
            public String createEmptyCommit(String parentSha, String message) {
                return retriggerSha;
            }
        };
        ResultProcessor retriggerProcessor = new ResultProcessor(
                store, gateway, retriggerMirror,
                new IntakeRepository(new jchaos.git.DefaultProcessRunner(clock), home, new jchaos.git.MirrorLock()),
                new PrerequisiteService(retriggerMirror, config), config, clock);

        String jobId = "job-fix-ci-1";
        String json = """
                {
                  "schema": "jchaos.result.v1",
                  "kind": "fix",
                  "bug_id": "JDK-8000006",
                  "outcome": "CI_UNRELATED",
                  "summary": "Unrelated CI failure"
                }
                """;
        store.run(Durability.NORMAL, w -> {
            w.insertJob(new NewJob(jobId, bugId, JobKind.FIX, "fp", 1));
            w.transitionJob(jobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(jobId, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson(json));
        });

        retriggerProcessor.processCandidate(store.candidate(bugId).orElseThrow());

        assertThat(store.candidate(bugId).orElseThrow().ciRetriggers()).isEqualTo(1);
        java.util.List<jchaos.store.Event> retriggers = store.eventsByType(jchaos.store.EventTypes.CI_RETRIGGER, 0, 10);
        assertThat(retriggers).hasSize(1);
        assertThat(retriggers.get(0).bugId()).contains(bugId);
        assertThat(retriggers.get(0).jobId()).contains(jobId);
        assertThat(retriggers.get(0).detailJson().orElseThrow())
                .contains("\"head_sha\":\"" + retriggerSha + "\"")
                .contains("\"count\":1")
                .contains("\"cause\":\"ci_unrelated\"");
        assertThat(store.eventsByType(jchaos.store.EventTypes.BRANCH_PUSHED, 0, 10))
                .singleElement()
                .satisfies(e -> assertThat(e.detailJson().orElseThrow()).contains("\"head_sha\":\"" + retriggerSha + "\""));
    }

    @Test
    void fixCiUnrelatedRerunsTheFailedJobsOfACompletedRunWithoutPushingACommit() {
        String bugId = "JDK-8000007";
        String branch = "backport/JDK-8000007-flaky";
        String head = "1111111111111111111111111111111111111111";
        long runId = 4242L;
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bugId, "Flaky CI", SHA_BASE));
            w.updateCandidate(bugId, Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.FIXING)
                    .setPrNumber(107)
                    .setBranch(branch)
                    .setIssueNumber(17));
            w.upsertCiRun(new jchaos.store.CiRun(
                    107,
                    head,
                    java.util.OptionalLong.of(runId),
                    Optional.of(SHA_BASE),
                    Optional.of("completed"),
                    Optional.of("failure"),
                    Optional.of("[{\"id\":1,\"name\":\"test-linux-x64-tier1\"}]"),
                    T0));
        });
        gateway.remoteBranchesMap.put(branch, head);

        String jobId = "job-fix-ci-2";
        String json = """
                {
                  "schema": "jchaos.result.v1",
                  "kind": "fix",
                  "bug_id": "JDK-8000007",
                  "outcome": "CI_UNRELATED",
                  "summary": "Unrelated CI failure"
                }
                """;
        store.run(Durability.NORMAL, w -> {
            w.insertJob(new NewJob(jobId, bugId, JobKind.FIX, "fp", 1));
            w.transitionJob(jobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(jobId, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson(json));
        });

        processor.processCandidate(store.candidate(bugId).orElseThrow());

        assertThat(gateway.rerunRuns).containsExactly(runId);
        assertThat(gateway.remoteBranchesMap).containsEntry(branch, head);
        assertThat(store.eventsByType(jchaos.store.EventTypes.BRANCH_PUSHED, 0, 10)).isEmpty();
        Candidate after = store.candidate(bugId).orElseThrow();
        assertThat(after.ciRetriggers()).isEqualTo(1);
        assertThat(after.status()).isEqualTo(CandidateStatus.PR_OPEN);
        assertThat(store.ciRun(107, head).orElseThrow().status()).contains("queued");
        assertThat(store.eventsByType(jchaos.store.EventTypes.CI_RETRIGGER, 0, 10))
                .singleElement()
                .satisfies(e -> assertThat(e.detailJson().orElseThrow())
                        .contains("\"method\":\"rerun_failed_jobs\"")
                        .contains("\"count\":1")
                        .contains("\"cause\":\"ci_unrelated\""));
    }
}
