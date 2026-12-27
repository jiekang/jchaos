package jchaos.store;

import java.time.Instant;
import jchaos.model.JobState;

/**
 * The new state and column changes of a compare-and-set job transition, for {@link StateWriter#transitionJob}. The
 * target state is mandatory. Every setter returns {@code this}.
 */
public final class JobPatch extends ColumnPatch<JobPatch.Column> {

    /** The patchable columns. {@code job_id}, {@code bug_id}, {@code kind}, {@code trigger_fingerprint} and {@code created_at} are fixed. */
    public enum Column {
        STATE,
        ATTEMPT,
        CONTAINER_ID,
        WORKTREE_PATH,
        LEASE_UNTIL,
        NOT_BEFORE,
        STARTED_AT,
        FINISHED_AT,
        SWEPT_AT,
        EXIT_CODE,
        FAILURE_REASON,
        RESULT_JSON
    }

    private JobPatch(JobState state) {
        super(Column.class);
        put(Column.STATE, state);
    }

    /** A patch that moves the job to {@code state}. */
    public static JobPatch to(JobState state) {
        return new JobPatch(state);
    }

    public JobState state() {
        return (JobState) changes().get(Column.STATE);
    }

    public JobPatch setAttempt(int attempt) {
        put(Column.ATTEMPT, attempt);
        return this;
    }

    public JobPatch setContainerId(String containerId) {
        put(Column.CONTAINER_ID, containerId);
        return this;
    }

    public JobPatch clearContainerId() {
        clear(Column.CONTAINER_ID);
        return this;
    }

    public JobPatch setWorktreePath(String worktreePath) {
        put(Column.WORKTREE_PATH, worktreePath);
        return this;
    }

    public JobPatch clearWorktreePath() {
        clear(Column.WORKTREE_PATH);
        return this;
    }

    public JobPatch setLeaseUntil(Instant leaseUntil) {
        put(Column.LEASE_UNTIL, leaseUntil);
        return this;
    }

    public JobPatch clearLeaseUntil() {
        clear(Column.LEASE_UNTIL);
        return this;
    }

    public JobPatch setNotBefore(Instant notBefore) {
        put(Column.NOT_BEFORE, notBefore);
        return this;
    }

    public JobPatch clearNotBefore() {
        clear(Column.NOT_BEFORE);
        return this;
    }

    public JobPatch setStartedAt(Instant startedAt) {
        put(Column.STARTED_AT, startedAt);
        return this;
    }

    public JobPatch setFinishedAt(Instant finishedAt) {
        put(Column.FINISHED_AT, finishedAt);
        return this;
    }

    public JobPatch clearFinishedAt() {
        clear(Column.FINISHED_AT);
        return this;
    }

    public JobPatch setSweptAt(Instant sweptAt) {
        put(Column.SWEPT_AT, sweptAt);
        return this;
    }

    public JobPatch clearSweptAt() {
        clear(Column.SWEPT_AT);
        return this;
    }

    public JobPatch setExitCode(int exitCode) {
        put(Column.EXIT_CODE, exitCode);
        return this;
    }

    public JobPatch setFailureReason(String failureReason) {
        put(Column.FAILURE_REASON, failureReason);
        return this;
    }

    public JobPatch clearFailureReason() {
        clear(Column.FAILURE_REASON);
        return this;
    }

    public JobPatch setResultJson(String resultJson) {
        put(Column.RESULT_JSON, resultJson);
        return this;
    }

    public JobPatch clearResultJson() {
        clear(Column.RESULT_JSON);
        return this;
    }
}
