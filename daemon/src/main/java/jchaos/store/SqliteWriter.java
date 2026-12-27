package jchaos.store;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import jchaos.model.CandidateStatus;
import jchaos.model.JobState;

/**
 * The {@link StateWriter} over the one write connection. Only used inside a transaction that
 * {@link SqliteStateStore#write} opened on the writer thread.
 */
final class SqliteWriter extends SqlReader implements StateWriter {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Connection connection;
    private final Clock clock;

    SqliteWriter(Path databasePath, Connection connection, Clock clock) {
        super(databasePath);
        this.connection = connection;
        this.clock = clock;
    }

    @Override
    <T> T read(SqlFunction<Connection, T> work) {
        try {
            return work.apply(connection);
        } catch (SQLException e) {
            throw new StoreException("state database query failed", e);
        }
    }

    private int update(String sql, Object... args) {
        return read(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                bind(statement, args);
                return statement.executeUpdate();
            }
        });
    }

    private Instant now() {
        return clock.instant();
    }

    // ---- candidates

    @Override
    public boolean insertCandidate(NewCandidate candidate) {
        Instant now = now();
        return update(
                        "INSERT INTO candidates (bug_id, title, upstream_commit, status, created_at, updated_at) "
                                + "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (bug_id) DO NOTHING",
                        candidate.bugId(),
                        candidate.title(),
                        candidate.upstreamCommit(),
                        CandidateStatus.DISCOVERED,
                        now,
                        now)
                > 0;
    }

    @Override
    public boolean updateCandidate(String bugId, Optional<CandidateStatus> expectedStatus, CandidatePatch patch) {
        return patchUpdate(
                "candidates", "bug_id", "status", bugId, expectedStatus.map(CandidateStatus::wire), patch.changes(), true);
    }

    @Override
    public boolean addPrerequisite(CandidatePrerequisite prerequisite) {
        return update(
                        "INSERT INTO candidate_prerequisites (bug_id, prerequisite_bug_id, prerequisite_commit) "
                                + "VALUES (?, ?, ?) ON CONFLICT (bug_id, prerequisite_bug_id) DO NOTHING",
                        prerequisite.bugId(),
                        prerequisite.prerequisiteBugId(),
                        prerequisite.prerequisiteCommit())
                > 0;
    }

    @Override
    public int removePrerequisites(String bugId) {
        return update("DELETE FROM candidate_prerequisites WHERE bug_id = ?", bugId);
    }

    // ---- jobs

    @Override
    public InsertJobResult insertJob(NewJob job) {
        boolean duplicate = first(
                        "SELECT 1 FROM jobs WHERE bug_id = ? AND kind = ? AND trigger_fingerprint = ?",
                        rs -> rs.getInt(1),
                        job.bugId(),
                        job.kind().wire(),
                        job.triggerFingerprint())
                .isPresent();
        if (duplicate) {
            return InsertJobResult.DUPLICATE_TRIGGER;
        }
        if (activeJob(job.bugId(), job.kind()).isPresent()) {
            return InsertJobResult.ACTIVE_JOB_EXISTS;
        }
        update(
                "INSERT INTO jobs (job_id, bug_id, kind, trigger_fingerprint, state, attempt, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                job.jobId(),
                job.bugId(),
                job.kind(),
                job.triggerFingerprint(),
                JobState.QUEUED,
                job.attempt(),
                now());
        return InsertJobResult.INSERTED;
    }

    @Override
    public boolean transitionJob(String jobId, JobState expected, JobPatch patch) {
        return patchUpdate("jobs", "job_id", "state", jobId, Optional.of(expected.wire()), patch.changes(), false);
    }

    @Override
    public boolean renewLease(String jobId, Instant leaseUntil) {
        return update("UPDATE jobs SET lease_until = ? WHERE job_id = ? AND state = ?", leaseUntil, jobId, JobState.RUNNING)
                > 0;
    }

    /**
     * {@code UPDATE table SET <patch columns> WHERE key = ? [AND <state column> = ?]}. Column names come from the patch
     * enums, never from callers, so they are safe to concatenate; every value is bound.
     */
    private boolean patchUpdate(
            String table,
            String keyColumn,
            String stateColumn,
            String key,
            Optional<String> expectedState,
            Map<? extends Enum<?>, Object> changes,
            boolean touchUpdatedAt) {
        List<String> assignments = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        changes.forEach((column, value) -> {
            assignments.add(column.name().toLowerCase(java.util.Locale.ROOT) + " = ?");
            args.add(value);
        });
        if (touchUpdatedAt) {
            assignments.add("updated_at = ?");
            args.add(now());
        }
        if (assignments.isEmpty()) {
            return exists(table, keyColumn, stateColumn, key, expectedState);
        }
        StringBuilder sql = new StringBuilder("UPDATE " + table + " SET " + String.join(", ", assignments)
                + " WHERE " + keyColumn + " = ?");
        args.add(key);
        expectedState.ifPresent(state -> {
            sql.append(" AND ").append(stateColumn).append(" = ?");
            args.add(state);
        });
        return update(sql.toString(), args.toArray()) > 0;
    }

    private boolean exists(
            String table, String keyColumn, String stateColumn, String key, Optional<String> expectedState) {
        String sql = "SELECT 1 FROM " + table + " WHERE " + keyColumn + " = ?"
                + expectedState.map(state -> " AND " + stateColumn + " = ?").orElse("");
        Object[] args = expectedState.isPresent() ? new Object[] {key, expectedState.get()} : new Object[] {key};
        return first(sql, rs -> rs.getInt(1), args).isPresent();
    }

    // ---- CI

    @Override
    public void upsertCiRun(CiRun run) {
        update(
                "INSERT INTO ci_runs (pr_number, head_sha, run_id, base_sha, status, conclusion, failed_jobs_json, "
                        + "observed_at, waiver_job_id, waived_jobs_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (pr_number, head_sha) DO UPDATE SET run_id = excluded.run_id, "
                        + "base_sha = excluded.base_sha, status = excluded.status, conclusion = excluded.conclusion, "
                        + "failed_jobs_json = excluded.failed_jobs_json, observed_at = excluded.observed_at, "
                        // A waiver covers one run and one failed-job set: it survives a re-observation of the same run
                        // and is replaced by the incoming (normally empty) one when the run or its failed jobs change.
                        + "waiver_job_id = CASE WHEN ci_runs.run_id IS excluded.run_id "
                        + "AND ci_runs.failed_jobs_json IS excluded.failed_jobs_json "
                        + "THEN ci_runs.waiver_job_id ELSE excluded.waiver_job_id END, "
                        + "waived_jobs_json = CASE WHEN ci_runs.run_id IS excluded.run_id "
                        + "AND ci_runs.failed_jobs_json IS excluded.failed_jobs_json "
                        + "THEN ci_runs.waived_jobs_json ELSE excluded.waived_jobs_json END",
                run.prNumber(),
                run.headSha(),
                run.runId().isPresent() ? run.runId().getAsLong() : null,
                run.baseSha().orElse(null),
                run.status().orElse(null),
                run.conclusion().orElse(null),
                run.failedJobsJson().orElse(null),
                run.observedAt(),
                run.waiverJobId().orElse(null),
                run.waivedJobsJson().orElse(null));
    }

    @Override
    public boolean recordCiWaiver(int prNumber, String headSha, long runId, String waiverJobId, String waivedJobsJson) {
        return update(
                        "UPDATE ci_runs SET waiver_job_id = ?, waived_jobs_json = ? "
                                + "WHERE pr_number = ? AND head_sha = ? AND run_id = ?",
                        waiverJobId,
                        waivedJobsJson,
                        prNumber,
                        headSha,
                        runId)
                > 0;
    }

    @Override
    public boolean clearCiWaiver(int prNumber, String headSha) {
        return update(
                        "UPDATE ci_runs SET waiver_job_id = NULL, waived_jobs_json = NULL "
                                + "WHERE pr_number = ? AND head_sha = ? AND waiver_job_id IS NOT NULL",
                        prNumber,
                        headSha)
                > 0;
    }

    // ---- events

    @Override
    public long appendEvent(NewEvent event) {
        String detail;
        try {
            detail = event.detail().isEmpty() ? null : JSON.writeValueAsString(event.detail());
        } catch (JsonProcessingException e) {
            throw new StoreException("event detail is not serialisable", e);
        }
        return read(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO events (ts, bug_id, job_id, type, detail_json) VALUES (?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS)) {
                bind(statement, now(), event.bugId().orElse(null), event.jobId().orElse(null), event.type(), detail);
                statement.executeUpdate();
                try (ResultSet keys = statement.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new SQLException("no generated event id");
                    }
                    return keys.getLong(1);
                }
            }
        });
    }

    // ---- sync state and statistics

    @Override
    public void putSyncState(String key, String value) {
        update(
                "INSERT INTO sync_state (key, value) VALUES (?, ?) "
                        + "ON CONFLICT (key) DO UPDATE SET value = excluded.value",
                key,
                value);
    }

    @Override
    public boolean removeSyncState(String key) {
        return update("DELETE FROM sync_state WHERE key = ?", key) > 0;
    }

    @Override
    public void countJobStarted(LocalDate day) {
        update(
                "INSERT INTO daily_stats (day, jobs_started) VALUES (?, 1) "
                        + "ON CONFLICT (day) DO UPDATE SET jobs_started = jobs_started + 1",
                day);
    }

    @Override
    public void addUsage(LocalDate day, OptionalLong tokens, OptionalDouble cost, OptionalInt turns) {
        update("INSERT INTO daily_stats (day) VALUES (?) ON CONFLICT (day) DO NOTHING", day);
        if (tokens.isPresent()) {
            update("UPDATE daily_stats SET tokens_used = COALESCE(tokens_used, 0) + ? WHERE day = ?", tokens.getAsLong(), day);
        }
        if (cost.isPresent()) {
            update("UPDATE daily_stats SET cost_used = COALESCE(cost_used, 0) + ? WHERE day = ?", cost.getAsDouble(), day);
        }
        if (turns.isPresent()) {
            update("UPDATE daily_stats SET turns_used = COALESCE(turns_used, 0) + ? WHERE day = ?", turns.getAsInt(), day);
        }
    }
}
