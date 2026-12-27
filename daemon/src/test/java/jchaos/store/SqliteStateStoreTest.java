package jchaos.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.TriageVerdict;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The state store against a temporary SQLite file (architecture 3.1, 3.4.5, 4.5, 14.1, 14.2). */
class SqliteStateStoreTest {

    private static final String SHA_A = "a".repeat(40);
    private static final String SHA_B = "b".repeat(40);
    private static final Instant T0 = Instant.parse("2027-01-19T02:00:00Z");

    @TempDir
    Path dir;

    private SqliteStateStore store;

    @BeforeEach
    void open() {
        store = SqliteStateStore.open(dir.resolve("state.db"), Clock.fixed(T0, ZoneOffset.UTC));
    }

    @AfterEach
    void close() {
        store.close();
    }

    private boolean flag(Durability durability, java.util.function.Function<StateWriter, Boolean> work) {
        return store.write(durability, work);
    }

    private int count(Durability durability, java.util.function.Function<StateWriter, Integer> work) {
        return store.write(durability, work);
    }

    private InsertJobResult insertResult(
            Durability durability, java.util.function.Function<StateWriter, InsertJobResult> work) {
        return store.write(durability, work);
    }

    private void candidate(String bugId) {
        store.run(Durability.NORMAL, w -> w.insertCandidate(new NewCandidate(bugId, "title " + bugId, SHA_A)));
    }

    // ---- candidates

    @Test
    void insertsACandidateOnceAndReadsItBack() {
        assertThat(flag(Durability.NORMAL, w -> w.insertCandidate(new NewCandidate("JDK-8212345", "Fix NPE", SHA_A))))
                .isTrue();
        assertThat(flag(Durability.NORMAL, w -> w.insertCandidate(new NewCandidate("JDK-8212345", "Other", SHA_B))))
                .isFalse();

        Candidate candidate = store.candidate("JDK-8212345").orElseThrow();
        assertThat(candidate.title()).isEqualTo("Fix NPE");
        assertThat(candidate.upstreamCommit()).isEqualTo(SHA_A);
        assertThat(candidate.status()).isEqualTo(CandidateStatus.DISCOVERED);
        assertThat(candidate.security()).isFalse();
        assertThat(candidate.triageVerdict()).isEmpty();
        assertThat(candidate.issueNumber()).isEmpty();
        assertThat(candidate.createdAt()).isEqualTo(T0);
        assertThat(candidate.updatedAt()).isEqualTo(T0);
        assertThat(store.candidate("JDK-8999999")).isEmpty();
    }

    @Test
    void theSchemaRejectsABadBugIdAndABadCommit() {
        assertThatThrownBy(() -> store.run(Durability.NORMAL, w -> w.insertCandidate(new NewCandidate("8212345", "t", SHA_A))))
                .isInstanceOf(StoreException.class);
        assertThatThrownBy(() -> store.run(Durability.NORMAL, w -> w.insertCandidate(new NewCandidate("JDK-8212345", "t", "abc"))))
                .isInstanceOf(StoreException.class);
    }

    @Test
    void updatesCandidateColumnsWithCompareAndSet() {
        candidate("JDK-8212345");

        boolean applied = store.write(
                Durability.NORMAL,
                w -> w.updateCandidate(
                        "JDK-8212345",
                        Optional.of(CandidateStatus.DISCOVERED),
                        CandidatePatch.status(CandidateStatus.STAGED)
                                .setTriage(TriageVerdict.ACCEPT, "clean")
                                .setIssueNumber(7)
                                .setSecurity(true)));
        assertThat(applied).isTrue();

        Candidate staged = store.candidate("JDK-8212345").orElseThrow();
        assertThat(staged.status()).isEqualTo(CandidateStatus.STAGED);
        assertThat(staged.triageVerdict()).contains(TriageVerdict.ACCEPT);
        assertThat(staged.triageReason()).contains("clean");
        assertThat(staged.issueNumber()).hasValue(7);
        assertThat(staged.security()).isTrue();

        boolean stale = store.write(
                Durability.NORMAL,
                w -> w.updateCandidate(
                        "JDK-8212345", Optional.of(CandidateStatus.DISCOVERED), CandidatePatch.status(CandidateStatus.QUEUED)));
        assertThat(stale).isFalse();
        assertThat(store.candidate("JDK-8212345").orElseThrow().status()).isEqualTo(CandidateStatus.STAGED);

        assertThat(flag(
                        Durability.NORMAL,
                        w -> w.updateCandidate("JDK-0000000", Optional.empty(), CandidatePatch.status(CandidateStatus.QUEUED))))
                .isFalse();
    }

    @Test
    void updatedAtComesFromTheClock() {
        Instant later = T0.plusSeconds(90);
        try (SqliteStateStore second = SqliteStateStore.open(dir.resolve("state.db"), Clock.fixed(later, ZoneOffset.UTC))) {
            candidate("JDK-8212345");
            second.run(
                    Durability.NORMAL,
                    w -> w.updateCandidate("JDK-8212345", Optional.empty(), CandidatePatch.create().setTitle("new")));
            Candidate row = second.candidate("JDK-8212345").orElseThrow();
            assertThat(row.createdAt()).isEqualTo(T0);
            assertThat(row.updatedAt()).isEqualTo(later);
        }
    }

    @Test
    void clearsColumnsWithTheNullSentinel() {
        candidate("JDK-8212345");
        store.run(
                Durability.NORMAL,
                w -> w.updateCandidate(
                        "JDK-8212345", Optional.empty(), CandidatePatch.create().setBranch("backport/x").setPrNumber(12)));
        assertThat(store.candidate("JDK-8212345").orElseThrow().prNumber()).hasValue(12);

        store.run(
                Durability.NORMAL,
                w -> w.updateCandidate("JDK-8212345", Optional.empty(), CandidatePatch.create().clearBranch().clearPrNumber()));
        Candidate cleared = store.candidate("JDK-8212345").orElseThrow();
        assertThat(cleared.branch()).isEmpty();
        assertThat(cleared.prNumber()).isEmpty();
    }

    @Test
    void findsCandidatesByStatusIssueAndPr() {
        candidate("JDK-8000001");
        candidate("JDK-8000002");
        store.run(
                Durability.NORMAL,
                w -> w.updateCandidate(
                        "JDK-8000002",
                        Optional.empty(),
                        CandidatePatch.status(CandidateStatus.PR_OPEN).setIssueNumber(5).setPrNumber(6)));

        assertThat(store.candidatesByStatus(Set.of(CandidateStatus.DISCOVERED)))
                .extracting(Candidate::bugId)
                .containsExactly("JDK-8000001");
        assertThat(store.candidatesByStatus(Set.of(CandidateStatus.DISCOVERED, CandidateStatus.PR_OPEN)))
                .extracting(Candidate::bugId)
                .containsExactly("JDK-8000001", "JDK-8000002");
        assertThat(store.candidatesByStatus(Set.of())).isEmpty();
        assertThat(store.candidateByIssue(5)).map(Candidate::bugId).contains("JDK-8000002");
        assertThat(store.candidateByPr(6)).map(Candidate::bugId).contains("JDK-8000002");
        assertThat(store.candidateByPr(99)).isEmpty();
    }

    @Test
    void oneIssueAndOnePrPerCandidate() {
        candidate("JDK-8000001");
        candidate("JDK-8000002");
        store.run(Durability.NORMAL, w -> w.updateCandidate("JDK-8000001", Optional.empty(), CandidatePatch.create().setIssueNumber(5)));

        assertThatThrownBy(() -> store.run(
                        Durability.NORMAL,
                        w -> w.updateCandidate("JDK-8000002", Optional.empty(), CandidatePatch.create().setIssueNumber(5))))
                .isInstanceOf(StoreException.class);
    }

    @Test
    void prerequisitesAreEdgesBetweenCandidates() {
        candidate("JDK-8000001");
        candidate("JDK-8000002");
        CandidatePrerequisite edge = new CandidatePrerequisite("JDK-8000002", "JDK-8000001", SHA_B);

        assertThat(flag(Durability.NORMAL, w -> w.addPrerequisite(edge))).isTrue();
        assertThat(flag(Durability.NORMAL, w -> w.addPrerequisite(edge))).isFalse();
        assertThat(store.prerequisitesOf("JDK-8000002")).containsExactly(edge);
        assertThat(store.dependentsOf("JDK-8000001")).containsExactly(edge);
        assertThat(store.prerequisitesOf("JDK-8000001")).isEmpty();

        assertThat(count(Durability.NORMAL, w -> w.removePrerequisites("JDK-8000002"))).isEqualTo(1);
        assertThat(store.prerequisitesOf("JDK-8000002")).isEmpty();
    }

    @Test
    void foreignKeysAndSelfEdgesAreEnforced() {
        candidate("JDK-8000001");
        assertThatThrownBy(() -> store.run(
                        Durability.NORMAL,
                        w -> w.addPrerequisite(new CandidatePrerequisite("JDK-8000001", "JDK-8999999", SHA_B))))
                .isInstanceOf(StoreException.class);
        assertThatThrownBy(() -> store.run(
                        Durability.NORMAL,
                        w -> w.addPrerequisite(new CandidatePrerequisite("JDK-8000001", "JDK-8000001", SHA_B))))
                .isInstanceOf(StoreException.class);
    }

    // ---- jobs

    @Test
    void insertJobIsIdempotentAndKeepsOneActiveJobPerBugAndKind() {
        NewJob first = new NewJob("01J0000000000000000000000A", "JDK-8000001", JobKind.AUTHOR, "fp1");

        assertThat(insertResult(Durability.NORMAL, w -> w.insertJob(first))).isEqualTo(InsertJobResult.INSERTED);
        assertThat(insertResult(
                        Durability.NORMAL,
                        w -> w.insertJob(new NewJob("01J0000000000000000000000B", "JDK-8000001", JobKind.AUTHOR, "fp1"))))
                .isEqualTo(InsertJobResult.DUPLICATE_TRIGGER);
        assertThat(insertResult(
                        Durability.NORMAL,
                        w -> w.insertJob(new NewJob("01J0000000000000000000000C", "JDK-8000001", JobKind.AUTHOR, "fp2"))))
                .isEqualTo(InsertJobResult.ACTIVE_JOB_EXISTS);
        assertThat(insertResult(
                        Durability.NORMAL,
                        w -> w.insertJob(new NewJob("01J0000000000000000000000D", "JDK-8000001", JobKind.REVIEW, "fp2"))))
                .isEqualTo(InsertJobResult.INSERTED);

        Job row = store.job("01J0000000000000000000000A").orElseThrow();
        assertThat(row.state()).isEqualTo(JobState.QUEUED);
        assertThat(row.attempt()).isEqualTo(1);
        assertThat(row.createdAt()).isEqualTo(T0);
        assertThat(store.job("01J0000000000000000000000B")).isEmpty();
        assertThat(store.activeJob("JDK-8000001", JobKind.AUTHOR)).map(Job::jobId).contains("01J0000000000000000000000A");
        assertThat(store.countJobs("JDK-8000001", JobKind.AUTHOR)).isEqualTo(1);
    }

    @Test
    void aTerminalJobFreesTheSlotForANewTrigger() {
        insertJob("01J0000000000000000000000A", "fp1");
        assertThat(flag(Durability.FULL, w -> w.transitionJob("01J0000000000000000000000A", JobState.QUEUED, JobPatch.to(JobState.CANCELLED))))
                .isTrue();

        assertThat(insertResult(
                        Durability.NORMAL,
                        w -> w.insertJob(new NewJob("01J0000000000000000000000B", "JDK-8000001", JobKind.AUTHOR, "fp2"))))
                .isEqualTo(InsertJobResult.INSERTED);
        assertThat(store.activeJob("JDK-8000001", JobKind.AUTHOR)).map(Job::jobId).contains("01J0000000000000000000000B");
        assertThat(store.latestJob("JDK-8000001", JobKind.AUTHOR)).map(Job::jobId).contains("01J0000000000000000000000B");
        assertThat(store.countJobs("JDK-8000001", JobKind.AUTHOR)).isEqualTo(2);
        assertThat(store.jobsOf("JDK-8000001")).extracting(Job::jobId).containsExactly("01J0000000000000000000000A", "01J0000000000000000000000B");
    }

    private void insertJob(String jobId, String fingerprint) {
        assertThat(insertResult(
                        Durability.NORMAL, w -> w.insertJob(new NewJob(jobId, "JDK-8000001", JobKind.AUTHOR, fingerprint))))
                .isEqualTo(InsertJobResult.INSERTED);
    }

    @Test
    void transitionsAreCompareAndSet() {
        insertJob("01J0000000000000000000000A", "fp1");
        Instant lease = T0.plusSeconds(600);

        JobPatch running = JobPatch.to(JobState.RUNNING)
                .setContainerId("c1")
                .setWorktreePath("/wt/1")
                .setLeaseUntil(lease)
                .setStartedAt(T0);
        assertThat(flag(Durability.FULL, w -> w.transitionJob("01J0000000000000000000000A", JobState.QUEUED, running)))
                .isTrue();
        // a second tick loses the race
        assertThat(flag(Durability.FULL, w -> w.transitionJob("01J0000000000000000000000A", JobState.QUEUED, running)))
                .isFalse();

        Job job = store.job("01J0000000000000000000000A").orElseThrow();
        assertThat(job.state()).isEqualTo(JobState.RUNNING);
        assertThat(job.containerId()).contains("c1");
        assertThat(job.worktreePath()).contains("/wt/1");
        assertThat(job.leaseUntil()).contains(lease);
        assertThat(job.startedAt()).contains(T0);

        assertThat(flag(Durability.NORMAL, w -> w.renewLease("01J0000000000000000000000A", lease.plusSeconds(60)))).isTrue();
        assertThat(store.job("01J0000000000000000000000A").orElseThrow().leaseUntil()).contains(lease.plusSeconds(60));

        JobPatch failed = JobPatch.to(JobState.FAILED)
                .setExitCode(137)
                .setFailureReason("OOM")
                .setResultJson("{\"a\":1}")
                .setFinishedAt(T0.plusSeconds(5))
                .clearLeaseUntil();
        assertThat(flag(Durability.FULL, w -> w.transitionJob("01J0000000000000000000000A", JobState.RUNNING, failed)))
                .isTrue();
        Job done = store.job("01J0000000000000000000000A").orElseThrow();
        assertThat(done.exitCode()).isEqualTo(OptionalInt.of(137));
        assertThat(done.failureReason()).contains("OOM");
        assertThat(done.resultJson()).contains("{\"a\":1}");
        assertThat(done.leaseUntil()).isEmpty();
        assertThat(flag(Durability.NORMAL, w -> w.renewLease("01J0000000000000000000000A", lease))).isFalse();
    }

    @Test
    void aRetryReturnsTheSameRowToQueuedWithABackoff() {
        insertJob("01J0000000000000000000000A", "fp1");
        store.run(Durability.FULL, w -> w.transitionJob("01J0000000000000000000000A", JobState.QUEUED, JobPatch.to(JobState.RUNNING)));
        store.run(
                Durability.FULL,
                w -> w.transitionJob("01J0000000000000000000000A", JobState.RUNNING, JobPatch.to(JobState.LOST)));
        Instant notBefore = T0.plusSeconds(300);
        store.run(
                Durability.NORMAL,
                w -> w.transitionJob(
                        "01J0000000000000000000000A",
                        JobState.LOST,
                        JobPatch.to(JobState.QUEUED).setAttempt(2).setNotBefore(notBefore).clearContainerId()));

        Job job = store.job("01J0000000000000000000000A").orElseThrow();
        assertThat(job.state()).isEqualTo(JobState.QUEUED);
        assertThat(job.attempt()).isEqualTo(2);
        assertThat(job.notBefore()).contains(notBefore);
        assertThat(store.jobsByState(Set.of(JobState.QUEUED))).hasSize(1);
        assertThat(store.jobsByState(Set.of(JobState.RUNNING, JobState.LOST))).isEmpty();
    }

    @Test
    void failedJobsToSweepReturnsOnlyFailedJobsWithWorktreePathFinishedByThreshold() {
        Instant cutoff = T0;
        Instant oldFinished = cutoff.minusSeconds(100);
        Instant futureFinished = cutoff.plusSeconds(100);

        // Job 1: FAILED with worktree_path, finished before cutoff -> returned
        insertJob("01J0000000000000000000000A", "fp1");
        store.run(Durability.FULL, w -> w.transitionJob("01J0000000000000000000000A", JobState.QUEUED,
                JobPatch.to(JobState.FAILED).setWorktreePath("/wt/A").setFinishedAt(oldFinished).setResultJson("{\"big\":\"result\"}")));

        // Job 2: FAILED without worktree_path, finished before cutoff -> not returned
        insertJob("01J0000000000000000000000B", "fp2");
        store.run(Durability.FULL, w -> w.transitionJob("01J0000000000000000000000B", JobState.QUEUED,
                JobPatch.to(JobState.FAILED).setFinishedAt(oldFinished)));

        // Job 3: FAILED with worktree_path, finished after cutoff -> not returned
        insertJob("01J0000000000000000000000C", "fp3");
        store.run(Durability.FULL, w -> w.transitionJob("01J0000000000000000000000C", JobState.QUEUED,
                JobPatch.to(JobState.FAILED).setWorktreePath("/wt/C").setFinishedAt(futureFinished)));

        List<FinishedJob> toSweep = store.failedJobsToSweep(cutoff);
        assertThat(toSweep).extracting(FinishedJob::jobId).containsExactly("01J0000000000000000000000A");
        FinishedJob item = toSweep.get(0);
        assertThat(item.bugId()).isEqualTo("JDK-8000001");
        assertThat(item.kind()).isEqualTo(JobKind.AUTHOR);
        assertThat(item.finishedAt()).contains(oldFinished);
        assertThat(item.worktreePath()).contains("/wt/A");
    }

    @Test
    void succeededJobsToSweepReturnsUnsweptJobsAndRespectsSweptAt() {
        Instant cutoff = T0;
        Instant finished = cutoff.minusSeconds(100);

        insertJob("01J0000000000000000000000A", "fp1");
        store.run(Durability.FULL, w -> w.transitionJob("01J0000000000000000000000A", JobState.QUEUED,
                JobPatch.to(JobState.SUCCEEDED).setFinishedAt(finished).setResultJson("{\"big\":\"result\"}")));

        // Unswept succeeded job is returned
        List<FinishedJob> toSweep = store.succeededJobsToSweep(cutoff);
        assertThat(toSweep).extracting(FinishedJob::jobId).containsExactly("01J0000000000000000000000A");

        // After swept_at >= finished_at, it is no longer returned
        Instant sweptAt = finished.plusSeconds(10);
        assertThat(flag(Durability.FULL, w -> w.transitionJob("01J0000000000000000000000A", JobState.SUCCEEDED,
                JobPatch.to(JobState.SUCCEEDED).setSweptAt(sweptAt)))).isTrue();
        assertThat(store.succeededJobsToSweep(cutoff)).isEmpty();

        // If finished_at becomes later than swept_at (requeued job finished again), it is returned again
        Instant reFinished = sweptAt.plusSeconds(30);
        assertThat(flag(Durability.FULL, w -> w.transitionJob("01J0000000000000000000000A", JobState.SUCCEEDED,
                JobPatch.to(JobState.SUCCEEDED).setFinishedAt(reFinished)))).isTrue();
        assertThat(store.succeededJobsToSweep(cutoff)).extracting(FinishedJob::jobId).containsExactly("01J0000000000000000000000A");

        // A succeeded job finished after cutoff is not returned
        assertThat(store.succeededJobsToSweep(reFinished.minusSeconds(1))).isEmpty();
    }

    @Test
    void sweepQueriesUseIndexesRatherThanScanningJobs() {
        // Unhinted queries use an index rather than a full table scan
        List<String> failedPlan = store.list(
                "EXPLAIN QUERY PLAN SELECT job_id, bug_id, kind, finished_at, worktree_path FROM jobs "
                        + "WHERE state = 'FAILED' AND worktree_path IS NOT NULL AND finished_at <= ? "
                        + "ORDER BY finished_at, job_id",
                rs -> rs.getString("detail"),
                SqlReader.sqlValue(T0));
        assertThat(failedPlan.stream().noneMatch(d -> d.contains("SCAN jobs"))).isTrue();
        assertThat(failedPlan.stream().anyMatch(d -> d.contains("USING INDEX"))).isTrue();

        List<String> succeededPlan = store.list(
                "EXPLAIN QUERY PLAN SELECT job_id, bug_id, kind, finished_at, worktree_path FROM jobs "
                        + "WHERE state = 'SUCCEEDED' AND (swept_at IS NULL OR swept_at < finished_at) AND finished_at <= ? "
                        + "ORDER BY finished_at, job_id",
                rs -> rs.getString("detail"),
                SqlReader.sqlValue(T0));
        assertThat(succeededPlan.stream().noneMatch(d -> d.contains("SCAN jobs"))).isTrue();
        assertThat(succeededPlan.stream().anyMatch(d -> d.contains("USING INDEX"))).isTrue();

        // The WHERE clauses match the partial indexes exactly, so SQLite accepts INDEXED BY for both partial indexes
        List<String> failedPartialPlan = store.list(
                "EXPLAIN QUERY PLAN SELECT job_id, bug_id, kind, finished_at, worktree_path FROM jobs INDEXED BY jobs_failed_sweep "
                        + "WHERE state = 'FAILED' AND worktree_path IS NOT NULL AND finished_at <= ? "
                        + "ORDER BY finished_at, job_id",
                rs -> rs.getString("detail"),
                SqlReader.sqlValue(T0));
        assertThat(failedPartialPlan.stream().anyMatch(d -> d.contains("USING INDEX jobs_failed_sweep"))).isTrue();

        List<String> succeededPartialPlan = store.list(
                "EXPLAIN QUERY PLAN SELECT job_id, bug_id, kind, finished_at, worktree_path FROM jobs INDEXED BY jobs_succeeded_sweep "
                        + "WHERE state = 'SUCCEEDED' AND (swept_at IS NULL OR swept_at < finished_at) AND finished_at <= ? "
                        + "ORDER BY finished_at, job_id",
                rs -> rs.getString("detail"),
                SqlReader.sqlValue(T0));
        assertThat(succeededPartialPlan.stream().anyMatch(d -> d.contains("USING INDEX jobs_succeeded_sweep"))).isTrue();
    }

    // ---- CI

    @Test
    void upsertsCiRuns() {
        CiRun first = new CiRun(12, SHA_A, OptionalLong.empty(), Optional.empty(), Optional.of(CiRun.STATUS_NOT_STARTED), Optional.empty(), Optional.empty(), T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(first));
        assertThat(store.ciRun(12, SHA_A)).contains(first);

        CiRun second = new CiRun(12, SHA_A, OptionalLong.of(99), Optional.of(SHA_B), Optional.of("completed"), Optional.of("failure"), Optional.of("[\"build-linux\"]"), T0.plusSeconds(60));
        store.run(Durability.NORMAL, w -> w.upsertCiRun(second));
        assertThat(store.ciRun(12, SHA_A)).contains(second);
        assertThat(store.ciRunsOf(12)).containsExactly(second);
        assertThat(store.ciRun(12, SHA_B)).isEmpty();
    }

    @Test
    void recordsAndClearsACiWaiverForOneRunOnly() {
        CiRun failed = new CiRun(12, SHA_A, OptionalLong.of(99), Optional.empty(), Optional.of("completed"), Optional.of("failure"), Optional.of("[\"test-linux\"]"), T0);
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failed));
        assertThat(store.ciRun(12, SHA_A)).hasValueSatisfying(r -> {
            assertThat(r.waiverJobId()).isEmpty();
            assertThat(r.waivedJobsJson()).isEmpty();
        });

        assertThat(flag(Durability.FULL, w -> w.recordCiWaiver(12, SHA_A, 98, "J1", "[\"test-linux\"]"))).as("another run").isFalse();
        assertThat(flag(Durability.FULL, w -> w.recordCiWaiver(12, SHA_B, 99, "J1", "[\"test-linux\"]"))).as("another head").isFalse();
        assertThat(flag(Durability.FULL, w -> w.recordCiWaiver(12, SHA_A, 99, "J1", "[\"test-linux\"]"))).isTrue();
        assertThat(store.ciRun(12, SHA_A)).hasValueSatisfying(r -> {
            assertThat(r.waiverJobId()).contains("J1");
            assertThat(r.waivedJobsJson()).contains("[\"test-linux\"]");
        });

        // observing the same run again keeps the waiver
        store.run(Durability.NORMAL, w -> w.upsertCiRun(failed));
        assertThat(store.ciRun(12, SHA_A).orElseThrow().waiverJobId()).contains("J1");

        // a different run (retrigger) or a different failed set drops it
        store.run(Durability.NORMAL, w -> w.upsertCiRun(new CiRun(12, SHA_A, OptionalLong.of(100), Optional.empty(), Optional.of("completed"), Optional.of("failure"), Optional.of("[\"test-linux\"]"), T0)));
        assertThat(store.ciRun(12, SHA_A).orElseThrow().waiverJobId()).isEmpty();
        assertThat(store.ciRun(12, SHA_A).orElseThrow().waivedJobsJson()).isEmpty();

        assertThat(flag(Durability.FULL, w -> w.recordCiWaiver(12, SHA_A, 100, "J2", "[\"test-linux\"]"))).isTrue();
        store.run(Durability.NORMAL, w -> w.upsertCiRun(new CiRun(12, SHA_A, OptionalLong.of(100), Optional.empty(), Optional.of("completed"), Optional.of("failure"), Optional.of("[\"test-linux\",\"test-mac\"]"), T0)));
        assertThat(store.ciRun(12, SHA_A).orElseThrow().waiverJobId()).isEmpty();

        assertThat(flag(Durability.FULL, w -> w.recordCiWaiver(12, SHA_A, 100, "J3", "[\"test-linux\"]"))).isTrue();
        assertThat(flag(Durability.FULL, w -> w.clearCiWaiver(12, SHA_A))).isTrue();
        assertThat(flag(Durability.FULL, w -> w.clearCiWaiver(12, SHA_A))).as("nothing left to clear").isFalse();
        assertThat(store.ciRun(12, SHA_A).orElseThrow().waiverJobId()).isEmpty();
    }

    // ---- events, intents

    @Test
    void appendsAndQueriesEvents() {
        long first = store.appendEvent(NewEvent.of(EventTypes.DAEMON_STARTED));
        long second = store.appendEvent(NewEvent.of(EventTypes.STATUS_CHANGED).bug("JDK-8000001").with("to", "staged"));
        long third = store.appendEvent(NewEvent.of(EventTypes.STATUS_CHANGED).bug("JDK-8000001").job("J1").with("to", "queued"));

        assertThat(second).isGreaterThan(first);
        assertThat(third).isGreaterThan(second);
        assertThat(store.eventsOf("JDK-8000001", 10)).extracting(Event::id).containsExactly(third, second);
        assertThat(store.eventsOf("JDK-8000001", 1)).extracting(Event::id).containsExactly(third);
        assertThat(store.eventsByType(EventTypes.STATUS_CHANGED, second, 10)).extracting(Event::id).containsExactly(third);
        Event event = store.eventsByType(EventTypes.STATUS_CHANGED, 0, 10).get(0);
        assertThat(event.detailJson()).contains("{\"to\":\"staged\"}");
        assertThat(event.ts()).isEqualTo(T0);
        assertThat(store.eventsByType(EventTypes.DAEMON_STARTED, 0, 10).get(0).detailJson()).isEmpty();
        assertThat(store.countEvents(EventTypes.STATUS_CHANGED, T0)).isEqualTo(2);
        assertThat(store.countEvents(EventTypes.STATUS_CHANGED, T0.plusSeconds(1))).isZero();
    }

    @Test
    void openIntentsAreThoseWithoutAnIntentDone() {
        Intent done = Intent.begin(store, "ensure_issue", "JDK-8000001", Optional.of("JDK-8000001"), Optional.empty());
        Intent open = Intent.begin(store, "push_branch", "backport/x", Optional.of("JDK-8000001"), Optional.empty());
        done.done("created");

        assertThat(store.openIntents()).extracting(Event::id).containsExactly(open.eventId());
        open.done("exists");
        assertThat(store.openIntents()).isEmpty();
    }

    @Test
    void commandAppliedIsTrueOnlyForAnAppliedCommandId() {
        String id = "01JABCDEF0123456789XYZ0123";
        assertThat(store.commandApplied(id)).isFalse();

        store.appendEvent(NewEvent.of(EventTypes.COMMAND_REJECTED).with("id", "01JREJECTED000000000000000").with("command", "cancel"));
        store.appendEvent(NewEvent.of(EventTypes.STATUS_CHANGED).with("id", id));
        assertThat(store.commandApplied(id)).isFalse();
        assertThat(store.commandApplied("01JREJECTED000000000000000")).isFalse();

        store.appendEvent(NewEvent.of(EventTypes.COMMAND_APPLIED).with("id", id).with("command", "pause"));
        assertThat(store.commandApplied(id)).isTrue();
        assertThat(store.commandApplied("01JABCDEF0123456789XYZ0124")).isFalse();
        boolean seenByWriter = store.write(Durability.NORMAL, w -> w.commandApplied(id));
        assertThat(seenByWriter).isTrue();
        try (ReadOnlyState readOnly = ReadOnlyState.open(dir.resolve("state.db"))) {
            assertThat(readOnly.commandApplied(id)).isTrue();
        }
    }

    // ---- sync state, stats

    @Test
    void syncStateIsAKeyValueStore() {
        assertThat(store.syncState(SyncKeys.BOOT_ID)).isEmpty();
        store.run(Durability.NORMAL, w -> w.putSyncState(SyncKeys.BOOT_ID, "one"));
        store.run(Durability.NORMAL, w -> w.putSyncState(SyncKeys.BOOT_ID, "two"));
        assertThat(store.syncState(SyncKeys.BOOT_ID)).contains("two");
        assertThat(flag(Durability.NORMAL, w -> w.removeSyncState(SyncKeys.BOOT_ID))).isTrue();
        assertThat(flag(Durability.NORMAL, w -> w.removeSyncState(SyncKeys.BOOT_ID))).isFalse();
        assertThat(store.syncState(SyncKeys.BOOT_ID)).isEmpty();
    }

    @Test
    void dailyStatsAccumulate() {
        LocalDate day = LocalDate.of(2027, 1, 19);
        assertThat(store.dailyStats(day)).isEmpty();

        store.run(Durability.NORMAL, w -> w.countJobStarted(day));
        store.run(Durability.NORMAL, w -> w.countJobStarted(day));
        store.run(Durability.NORMAL, w -> w.addUsage(day, OptionalLong.of(100), OptionalDouble.of(1.5), OptionalInt.empty()));
        store.run(Durability.NORMAL, w -> w.addUsage(day, OptionalLong.of(50), OptionalDouble.empty(), OptionalInt.of(3)));

        DailyStats stats = store.dailyStats(day).orElseThrow();
        assertThat(stats.jobsStarted()).isEqualTo(2);
        assertThat(stats.tokensUsed()).isEqualTo(OptionalLong.of(150));
        assertThat(stats.costUsed()).isEqualTo(OptionalDouble.of(1.5));
        assertThat(stats.turnsUsed()).isEqualTo(OptionalInt.of(3));
    }

    @Test
    void usageNeverReportedStaysAbsent() {
        LocalDate day = LocalDate.of(2027, 1, 20);
        store.run(Durability.NORMAL, w -> w.addUsage(day, OptionalLong.empty(), OptionalDouble.empty(), OptionalInt.empty()));
        DailyStats stats = store.dailyStats(day).orElseThrow();
        assertThat(stats.tokensUsed()).isEmpty();
        assertThat(stats.costUsed()).isEmpty();
        assertThat(stats.turnsUsed()).isEmpty();
    }

    // ---- transactions

    @Test
    void aThrowingTransactionRollsBackAndRethrowsTheSameException() {
        IllegalStateException boom = new IllegalStateException("boom");

        assertThatThrownBy(() -> store.run(Durability.NORMAL, w -> {
                    w.insertCandidate(new NewCandidate("JDK-8000001", "t", SHA_A));
                    w.appendEvent(NewEvent.of(EventTypes.DAEMON_STARTED));
                    throw boom;
                }))
                .isSameAs(boom);

        assertThat(store.candidate("JDK-8000001")).isEmpty();
        assertThat(store.eventsByType(EventTypes.DAEMON_STARTED, 0, 10)).isEmpty();
        // the writer still works afterwards
        candidate("JDK-8000002");
        assertThat(store.candidate("JDK-8000002")).isPresent();
    }

    @Test
    void aFailingStatementRollsBackTheWholeTransaction() {
        candidate("JDK-8000001");
        assertThatThrownBy(() -> store.run(Durability.NORMAL, w -> {
                    w.insertCandidate(new NewCandidate("JDK-8000002", "t", SHA_A));
                    w.addPrerequisite(new CandidatePrerequisite("JDK-8000002", "JDK-8999999", SHA_B));
                }))
                .isInstanceOf(StoreException.class);
        assertThat(store.candidate("JDK-8000002")).isEmpty();
    }

    @Test
    void readsInsideATransactionSeeItsOwnWrites() {
        boolean seen = store.write(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate("JDK-8000001", "t", SHA_A));
            return w.candidate("JDK-8000001").isPresent();
        });
        assertThat(seen).isTrue();
    }

    @Test
    void durabilityMapsToTheSynchronousPragma() {
        assertThat(synchronousInside(Durability.NORMAL)).isEqualTo(1);
        assertThat(synchronousInside(Durability.FULL)).isEqualTo(2);
        assertThat(synchronousInside(Durability.NORMAL)).isEqualTo(1);
    }

    private int writerPragma(String name) {
        return store.write(Durability.NORMAL, w -> ((SqlReader) w)
                .first("PRAGMA " + name, rs -> rs.getInt(1))
                .orElseThrow());
    }

    private int synchronousInside(Durability durability) {
        return store.write(durability, w -> ((SqlReader) w)
                .first("PRAGMA synchronous", rs -> rs.getInt(1))
                .orElseThrow());
    }

    @Test
    void theConnectionsUseWalForeignKeysAndTheBusyTimeout() {
        assertThat(store.first("PRAGMA journal_mode", rs -> rs.getString(1))).contains("wal");
        assertThat(store.first("PRAGMA foreign_keys", rs -> rs.getInt(1))).contains(1);
        assertThat(store.first("PRAGMA busy_timeout", rs -> rs.getInt(1))).contains(5000);
        assertThat(writerPragma("busy_timeout")).isEqualTo(5000);
        assertThat(writerPragma("foreign_keys")).isEqualTo(1);
    }

    @Test
    void readConnectionsCannotWrite() {
        assertThatThrownBy(() -> store.first("DELETE FROM candidates", rs -> rs.getInt(1))).isInstanceOf(StoreException.class);
    }

    @Test
    void nestedWriteIsRefused() {
        assertThatThrownBy(() -> store.run(Durability.NORMAL, w -> store.appendEvent(NewEvent.of(EventTypes.DAEMON_STARTED))))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void concurrentWritersAreSerialised() throws Exception {
        int threads = 8;
        int perThread = 25;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    for (int i = 0; i < perThread; i++) {
                        store.appendEvent(NewEvent.of(EventTypes.STATUS_CHANGED));
                        store.countEvents(EventTypes.STATUS_CHANGED, T0);
                    }
                }));
            }
            for (Future<?> future : futures) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(store.countEvents(EventTypes.STATUS_CHANGED, T0)).isEqualTo(threads * perThread);
    }

    // ---- database

    @Test
    void aCommittedTransactionSurvivesReopening() {
        candidate("JDK-8000001");
        store.close();

        try (SqliteStateStore reopened = SqliteStateStore.open(dir.resolve("state.db"), Clock.systemUTC())) {
            assertThat(reopened.candidate("JDK-8000001")).isPresent();
        }
        open();
    }

    @Test
    void backsUpToANewFile() throws IOException {
        candidate("JDK-8000001");
        Path target = dir.resolve("backup.db");

        store.backupTo(target);

        assertThat(target).exists();
        try (ReadOnlyState backup = ReadOnlyState.open(target)) {
            assertThat(backup.candidate("JDK-8000001")).isPresent();
            assertThat(backup.integrityProblems()).isEmpty();
        }
        assertThatThrownBy(() -> store.backupTo(target)).isInstanceOf(IllegalArgumentException.class);
        assertThat(Files.size(target)).isPositive();
    }

    @Test
    void reportsNoIntegrityProblemsOnAHealthyDatabase() {
        assertThat(store.integrityProblems()).isEmpty();
        assertThat(store.databasePath()).isEqualTo(dir.resolve("state.db"));
    }

    @Test
    void theReadOnlyOpenerReadsAndNeverWrites() {
        candidate("JDK-8000001");

        try (ReadOnlyState readOnly = ReadOnlyState.open(dir.resolve("state.db"))) {
            assertThat(readOnly.candidate("JDK-8000001")).isPresent();
            assertThat(readOnly.integrityProblems()).isEmpty();
            assertThatThrownBy(() -> readOnly.first("DELETE FROM candidates", rs -> rs.getInt(1)))
                    .isInstanceOf(StoreException.class);
        }
        assertThatThrownBy(() -> ReadOnlyState.open(dir.resolve("missing.db"))).isInstanceOf(StoreException.class);
        assertThat(store.candidate("JDK-8000001")).isPresent();
    }

    @Test
    void aClosedStoreRefusesWork() {
        store.close();
        assertThatThrownBy(() -> store.candidate("JDK-8000001")).isInstanceOf(StoreException.class);
        assertThatThrownBy(() -> store.appendEvent(NewEvent.of(EventTypes.DAEMON_STARTED))).isInstanceOf(StoreException.class);
        open();
    }

    @Test
    void theMigrationIsAppliedOnceAndTheSchemaVersionIsRecorded() {
        store.close();
        // reopening runs Flyway again: a no-op
        open();
        assertThat(store.first("SELECT count(*) FROM flyway_schema_history WHERE success = 1", rs -> rs.getInt(1))).contains(3);
    }

    @Test
    void tablesAreStrict() {
        List<Integer> strict = store.list("SELECT strict FROM pragma_table_list WHERE schema = 'main' AND name IN "
                + "('candidates', 'candidate_prerequisites', 'jobs', 'ci_runs', 'events', 'daily_stats', 'sync_state')",
                rs -> rs.getInt(1));
        assertThat(strict).hasSize(7).containsOnly(1);
    }
}
