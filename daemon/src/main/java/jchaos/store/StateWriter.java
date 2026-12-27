package jchaos.store;

import java.time.Instant;
import java.time.LocalDate;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import jchaos.model.JobState;

/**
 * The write side of the state database, valid only inside one {@link StateStore#write transaction}. The transaction
 * commits when the work returns normally and rolls back when it throws. Instances must not be kept or used from
 * another thread.
 *
 * <p>{@code created_at}, {@code updated_at}, {@code observed_at} and event timestamps that the caller does not supply
 * come from the store's {@link java.time.Clock}.
 */
public interface StateWriter extends StateReader {

    // ---- candidates

    /** @return {@code false} if the bug already has a candidate row, in which case nothing is changed */
    boolean insertCandidate(NewCandidate candidate);

    /**
     * Applies {@code patch} to the candidate and sets {@code updated_at}.
     *
     * @param bugId          the candidate
     * @param expectedStatus when present, the update happens only if the current status equals it (compare and set)
     * @return {@code false} if the candidate does not exist or the expected status did not match
     */
    boolean updateCandidate(String bugId, java.util.Optional<jchaos.model.CandidateStatus> expectedStatus, CandidatePatch patch);

    /** @return {@code false} if the edge exists already */
    boolean addPrerequisite(CandidatePrerequisite prerequisite);

    /** Removes every prerequisite edge of {@code bugId}. @return the number of rows removed */
    int removePrerequisites(String bugId);

    // ---- jobs

    /** Inserts a {@code QUEUED} job. Idempotent: see {@link InsertJobResult}. */
    InsertJobResult insertJob(NewJob job);

    /**
     * Compare-and-set transition ({@code UPDATE ... WHERE job_id = ? AND state = ?}), so concurrent ticks cannot
     * double-dispatch (architecture 3.1). Run it with {@link Durability#FULL} when the target state is
     * {@code RUNNING} or terminal.
     *
     * @return {@code false} if the job does not exist or is not in {@code expected}
     */
    boolean transitionJob(String jobId, JobState expected, JobPatch patch);

    /** Sets {@code lease_until} of a {@code RUNNING} job. @return {@code false} if the job is not {@code RUNNING} */
    boolean renewLease(String jobId, Instant leaseUntil);

    // ---- CI

    /**
     * Inserts or replaces the {@code (pr_number, head_sha)} row. The waiver columns of an existing row are kept while
     * the run id and failed jobs are unchanged, and replaced by those of {@code run} (normally empty) when they change.
     */
    void upsertCiRun(CiRun run);

    /**
     * Records a CI waiver (architecture 8.3.1) on the row of {@code (prNumber, headSha)}, provided it still holds run
     * {@code runId}. Run it with {@link Durability#FULL}, since the Merge Gate relies on it.
     *
     * @return {@code false} if there is no such row for that run
     */
    boolean recordCiWaiver(int prNumber, String headSha, long runId, String waiverJobId, String waivedJobsJson);

    /** Clears a recorded waiver. @return {@code false} if the row has none */
    boolean clearCiWaiver(int prNumber, String headSha);

    // ---- events

    /** Appends an event and returns its id. */
    long appendEvent(NewEvent event);

    // ---- sync state and statistics

    void putSyncState(String key, String value);

    /** @return {@code true} if the key existed */
    boolean removeSyncState(String key);

    /** Adds one to {@code jobs_started} of {@code day}, creating the row. */
    void countJobStarted(LocalDate day);

    /** Adds the given usage to {@code day}. An absent value adds nothing and leaves a stored value alone. */
    void addUsage(LocalDate day, OptionalLong tokens, OptionalDouble cost, OptionalInt turns);
}
