package jchaos.store;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;

/**
 * The read side of the state database. Implemented by {@link StateStore} (read connections, WAL permits concurrent
 * readers), by {@link StateWriter} (reads inside a transaction see that transaction's own writes), and by a read-only
 * opener used by {@code jchaosctl status}, {@code jobs} and {@code doctor}, which never write ({@code jchaos.cli}).
 *
 * <p>Every method is a short query and may be called from any thread.
 */
public interface StateReader {

    // ---- candidates

    Optional<Candidate> candidate(String bugId);

    /** Candidates in any of {@code statuses}, oldest {@code created_at} first. */
    List<Candidate> candidatesByStatus(Set<CandidateStatus> statuses);

    Optional<Candidate> candidateByIssue(int issueNumber);

    Optional<Candidate> candidateByPr(int prNumber);

    /** The prerequisites of {@code bugId}. */
    List<CandidatePrerequisite> prerequisitesOf(String bugId);

    /** The candidates that list {@code prerequisiteBugId} as a prerequisite. */
    List<CandidatePrerequisite> dependentsOf(String prerequisiteBugId);

    // ---- jobs

    Optional<Job> job(String jobId);

    /** Jobs in any of {@code states}, oldest {@code created_at} first. */
    List<Job> jobsByState(Set<JobState> states);

    /** Every job of {@code bugId} (or of a release tag), oldest first. */
    List<Job> jobsOf(String bugId);

    /** The one non-terminal job of {@code (bugId, kind)}, if any. */
    Optional<Job> activeJob(String bugId, JobKind kind);

    /** The newest row of {@code (bugId, kind)}: the source of attempt accounting (architecture 5.3 rule 5). */
    Optional<Job> latestJob(String bugId, JobKind kind);

    /** The number of rows of {@code (bugId, kind)}, for example the {@code fix} ceiling of a PR. */
    int countJobs(String bugId, JobKind kind);

    /** Failed jobs with a worktree path that finished on or before {@code finishedBy}, oldest first. */
    List<FinishedJob> failedJobsToSweep(Instant finishedBy);

    /** Succeeded jobs that need directory cleanup and finished on or before {@code finishedBy}, oldest first. */
    List<FinishedJob> succeededJobsToSweep(Instant finishedBy);

    // ---- CI

    Optional<CiRun> ciRun(int prNumber, String headSha);

    /** The cached runs of a PR, newest {@code observed_at} first. */
    List<CiRun> ciRunsOf(int prNumber);

    // ---- events

    /** The newest {@code limit} events of {@code bugId}, newest first. */
    List<Event> eventsOf(String bugId, int limit);

    /** Events of {@code type} with {@code id > afterId}, oldest first, at most {@code limit}. */
    List<Event> eventsByType(String type, long afterId, int limit);

    /** Events of any type with {@code id > afterId}, oldest first, at most {@code limit}. */
    List<Event> eventsAfter(long afterId, int limit);

    /** The id of the newest event, or 0 when there is none. */
    long lastEventId();

    /** The number of events of {@code type} written at or after {@code since}. */
    long countEvents(String type, Instant since);

    /** The number of events of {@code type} written at or after {@code since} and before {@code until}. */
    long countEvents(String type, Instant since, Instant until);

    /** The events of {@code type} written at or after {@code since} and before {@code until}, oldest first. */
    List<Event> eventsBetween(String type, Instant since, Instant until);

    /**
     * The {@code intent} events that have no {@code intent_done} event pointing at them: the starting point of the
     * GitHub reconciliation of architecture 3.4.4, oldest first. See {@link Intent}.
     */
    List<Event> openIntents();

    /**
     * Whether a {@code command_applied} event carries {@code commandId} in its {@code id} detail field: the idempotency
     * check of architecture 14.4. Only applied commands count, not rejected ones.
     */
    boolean commandApplied(String commandId);

    // ---- sync state and statistics

    Optional<String> syncState(String key);

    Optional<DailyStats> dailyStats(LocalDate day);

    // ---- database

    /** The database file. */
    Path databasePath();

    /**
     * The lines that {@code PRAGMA integrity_check} reports, empty when the database is healthy. Used by the recovery
     * pass (architecture 3.4.3 step 2) and by {@code doctor}.
     */
    List<String> integrityProblems();
}
