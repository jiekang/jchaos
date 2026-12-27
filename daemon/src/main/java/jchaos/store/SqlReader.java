package jchaos.store;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.Collectors;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.TriageVerdict;

/**
 * The SQL of every {@link StateReader} query, shared by the store (pooled read connections), the writer (the write
 * connection) and the read-only opener. Parameters are always bound, never concatenated (security rule 9).
 */
abstract class SqlReader implements StateReader {

    private static final String ACTIVE_STATES = states(true);

    private final Path databasePath;

    SqlReader(Path databasePath) {
        this.databasePath = databasePath;
    }

    /** Runs {@code work} with a connection that is valid for the duration of the call only. */
    abstract <T> T read(SqlFunction<Connection, T> work);

    @FunctionalInterface
    interface RowMapper<T> {
        T map(ResultSet rs) throws SQLException;
    }

    // ---- candidates

    @Override
    public Optional<Candidate> candidate(String bugId) {
        return first("SELECT * FROM candidates WHERE bug_id = ?", SqlReader::candidateRow, bugId);
    }

    @Override
    public List<Candidate> candidatesByStatus(Set<CandidateStatus> statuses) {
        if (statuses.isEmpty()) {
            return List.of();
        }
        Object[] args = statuses.stream().map(CandidateStatus::wire).toArray();
        return list(
                "SELECT * FROM candidates WHERE status IN (" + placeholders(args.length)
                        + ") ORDER BY created_at, bug_id",
                SqlReader::candidateRow,
                args);
    }

    @Override
    public Optional<Candidate> candidateByIssue(int issueNumber) {
        return first("SELECT * FROM candidates WHERE issue_number = ?", SqlReader::candidateRow, issueNumber);
    }

    @Override
    public Optional<Candidate> candidateByPr(int prNumber) {
        return first("SELECT * FROM candidates WHERE pr_number = ?", SqlReader::candidateRow, prNumber);
    }

    @Override
    public List<CandidatePrerequisite> prerequisitesOf(String bugId) {
        return list(
                "SELECT * FROM candidate_prerequisites WHERE bug_id = ? ORDER BY prerequisite_bug_id",
                SqlReader::prerequisiteRow,
                bugId);
    }

    @Override
    public List<CandidatePrerequisite> dependentsOf(String prerequisiteBugId) {
        return list(
                "SELECT * FROM candidate_prerequisites WHERE prerequisite_bug_id = ? ORDER BY bug_id",
                SqlReader::prerequisiteRow,
                prerequisiteBugId);
    }

    // ---- jobs

    @Override
    public Optional<Job> job(String jobId) {
        return first("SELECT * FROM jobs WHERE job_id = ?", SqlReader::jobRow, jobId);
    }

    @Override
    public List<Job> jobsByState(Set<JobState> states) {
        if (states.isEmpty()) {
            return List.of();
        }
        Object[] args = states.stream().map(JobState::wire).toArray();
        return list(
                "SELECT * FROM jobs WHERE state IN (" + placeholders(args.length) + ") ORDER BY created_at, job_id",
                SqlReader::jobRow,
                args);
    }

    @Override
    public List<Job> jobsOf(String bugId) {
        return list("SELECT * FROM jobs WHERE bug_id = ? ORDER BY created_at, job_id", SqlReader::jobRow, bugId);
    }

    @Override
    public Optional<Job> activeJob(String bugId, JobKind kind) {
        return first(
                "SELECT * FROM jobs WHERE bug_id = ? AND kind = ? AND state IN (" + ACTIVE_STATES + ")",
                SqlReader::jobRow,
                bugId,
                kind.wire());
    }

    @Override
    public Optional<Job> latestJob(String bugId, JobKind kind) {
        return first(
                "SELECT * FROM jobs WHERE bug_id = ? AND kind = ? ORDER BY created_at DESC, rowid DESC LIMIT 1",
                SqlReader::jobRow,
                bugId,
                kind.wire());
    }

    @Override
    public int countJobs(String bugId, JobKind kind) {
        return first("SELECT count(*) FROM jobs WHERE bug_id = ? AND kind = ?", rs -> rs.getInt(1), bugId, kind.wire())
                .orElse(0);
    }

    @Override
    public List<FinishedJob> failedJobsToSweep(Instant finishedBy) {
        return list(
                "SELECT job_id, bug_id, kind, finished_at, worktree_path FROM jobs "
                        + "WHERE state = 'FAILED' AND worktree_path IS NOT NULL AND finished_at <= ? "
                        + "ORDER BY finished_at, job_id",
                SqlReader::finishedJobRow,
                sqlValue(finishedBy));
    }

    @Override
    public List<FinishedJob> succeededJobsToSweep(Instant finishedBy) {
        return list(
                "SELECT job_id, bug_id, kind, finished_at, worktree_path FROM jobs "
                        + "WHERE state = 'SUCCEEDED' AND (swept_at IS NULL OR swept_at < finished_at) AND finished_at <= ? "
                        + "ORDER BY finished_at, job_id",
                SqlReader::finishedJobRow,
                sqlValue(finishedBy));
    }

    // ---- CI

    @Override
    public Optional<CiRun> ciRun(int prNumber, String headSha) {
        return first(
                "SELECT * FROM ci_runs WHERE pr_number = ? AND head_sha = ?", SqlReader::ciRunRow, prNumber, headSha);
    }

    @Override
    public List<CiRun> ciRunsOf(int prNumber) {
        return list(
                "SELECT * FROM ci_runs WHERE pr_number = ? ORDER BY observed_at DESC, head_sha",
                SqlReader::ciRunRow,
                prNumber);
    }

    // ---- events

    @Override
    public List<Event> eventsOf(String bugId, int limit) {
        return list("SELECT * FROM events WHERE bug_id = ? ORDER BY id DESC LIMIT ?", SqlReader::eventRow, bugId, limit);
    }

    @Override
    public List<Event> eventsByType(String type, long afterId, int limit) {
        return list(
                "SELECT * FROM events WHERE type = ? AND id > ? ORDER BY id LIMIT ?",
                SqlReader::eventRow,
                type,
                afterId,
                limit);
    }

    @Override
    public List<Event> eventsAfter(long afterId, int limit) {
        return list("SELECT * FROM events WHERE id > ? ORDER BY id LIMIT ?", SqlReader::eventRow, afterId, limit);
    }

    @Override
    public long lastEventId() {
        return first("SELECT coalesce(max(id), 0) FROM events", rs -> rs.getLong(1)).orElse(0L);
    }

    @Override
    public long countEvents(String type, Instant since) {
        return first("SELECT count(*) FROM events WHERE type = ? AND ts >= ?", rs -> rs.getLong(1), type, since)
                .orElse(0L);
    }

    @Override
    public long countEvents(String type, Instant since, Instant until) {
        return first(
                        "SELECT count(*) FROM events WHERE type = ? AND ts >= ? AND ts < ?",
                        rs -> rs.getLong(1),
                        type,
                        since,
                        until)
                .orElse(0L);
    }

    @Override
    public List<Event> eventsBetween(String type, Instant since, Instant until) {
        return list(
                "SELECT * FROM events WHERE type = ? AND ts >= ? AND ts < ? ORDER BY id",
                SqlReader::eventRow,
                type,
                since,
                until);
    }

    @Override
    public List<Event> openIntents() {
        return list(
                "SELECT * FROM events e WHERE e.type = ? AND NOT EXISTS ("
                        + "SELECT 1 FROM events d WHERE d.type = ? AND json_extract(d.detail_json, '$."
                        + Intent.INTENT_FIELD + "') = e.id) ORDER BY e.id",
                SqlReader::eventRow,
                EventTypes.INTENT,
                EventTypes.INTENT_DONE);
    }

    @Override
    public boolean commandApplied(String commandId) {
        return first(
                        "SELECT 1 FROM events WHERE type = ? AND json_extract(detail_json, '$.id') = ? LIMIT 1",
                        rs -> rs.getInt(1),
                        EventTypes.COMMAND_APPLIED,
                        commandId)
                .isPresent();
    }

    // ---- sync state and statistics

    @Override
    public Optional<String> syncState(String key) {
        return first("SELECT value FROM sync_state WHERE key = ?", rs -> rs.getString(1), key);
    }

    @Override
    public Optional<DailyStats> dailyStats(LocalDate day) {
        return first("SELECT * FROM daily_stats WHERE day = ?", SqlReader::dailyStatsRow, day.toString());
    }

    // ---- database

    @Override
    public Path databasePath() {
        return databasePath;
    }

    @Override
    public List<String> integrityProblems() {
        List<String> lines = list("PRAGMA integrity_check", rs -> rs.getString(1));
        return lines.size() == 1 && "ok".equals(lines.get(0)) ? List.of() : lines;
    }

    // ---- query helpers

    final <T> List<T> list(String sql, RowMapper<T> mapper, Object... args) {
        return read(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                bind(statement, args);
                try (ResultSet rs = statement.executeQuery()) {
                    List<T> rows = new ArrayList<>();
                    while (rs.next()) {
                        rows.add(mapper.map(rs));
                    }
                    return rows;
                }
            }
        });
    }

    final <T> Optional<T> first(String sql, RowMapper<T> mapper, Object... args) {
        List<T> rows = list(sql, mapper, args);
        return rows.isEmpty() ? Optional.empty() : Optional.ofNullable(rows.get(0));
    }

    /** Binds {@code args} in order. See {@link #sqlValue}. */
    static void bind(PreparedStatement statement, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            Object value = sqlValue(args[i]);
            if (value == null) {
                statement.setNull(i + 1, java.sql.Types.NULL);
            } else {
                statement.setObject(i + 1, value);
            }
        }
    }

    /** The stored form of a value: wire names for enums, UTC ISO-8601 seconds for instants, 0 or 1 for booleans. */
    static Object sqlValue(Object value) {
        if (value == ColumnPatch.NULL) {
            return null;
        }
        return switch (value) {
            case null -> null;
            case Instant instant -> instant.truncatedTo(ChronoUnit.SECONDS).toString();
            case Boolean flag -> flag ? 1 : 0;
            case CandidateStatus status -> status.wire();
            case JobState state -> state.wire();
            case JobKind kind -> kind.wire();
            case TriageVerdict verdict -> verdict.wire();
            case LocalDate day -> day.toString();
            case Optional<?> optional -> sqlValue(optional.orElse(null));
            default -> value;
        };
    }

    static String placeholders(int count) {
        return String.join(",", java.util.Collections.nCopies(count, "?"));
    }

    private static String states(boolean active) {
        return java.util.Arrays.stream(JobState.values())
                .filter(state -> state.isActive() == active)
                .map(state -> "'" + state.wire() + "'")
                .collect(Collectors.joining(","));
    }

    // ---- row mapping

    private static Candidate candidateRow(ResultSet rs) throws SQLException {
        return new Candidate(
                rs.getString("bug_id"),
                rs.getString("title"),
                rs.getString("upstream_commit"),
                rs.getInt("security") != 0,
                optional(rs, "triage_verdict").map(TriageVerdict::fromWire),
                optional(rs, "triage_reason"),
                CandidateStatus.fromWire(rs.getString("status")),
                optionalInt(rs, "issue_number"),
                optional(rs, "branch"),
                optionalInt(rs, "pr_number"),
                rs.getInt("ci_retriggers"),
                rs.getInt("prerequisite_epoch"),
                optional(rs, "failure_reason"),
                optional(rs, "merge_commit"),
                Instant.parse(rs.getString("created_at")),
                Instant.parse(rs.getString("updated_at")));
    }

    private static CandidatePrerequisite prerequisiteRow(ResultSet rs) throws SQLException {
        return new CandidatePrerequisite(
                rs.getString("bug_id"), rs.getString("prerequisite_bug_id"), rs.getString("prerequisite_commit"));
    }

    private static Job jobRow(ResultSet rs) throws SQLException {
        return new Job(
                rs.getString("job_id"),
                rs.getString("bug_id"),
                JobKind.fromWire(rs.getString("kind")),
                rs.getString("trigger_fingerprint"),
                JobState.fromWire(rs.getString("state")),
                rs.getInt("attempt"),
                optional(rs, "container_id"),
                optional(rs, "worktree_path"),
                optional(rs, "lease_until").map(Instant::parse),
                optional(rs, "not_before").map(Instant::parse),
                Instant.parse(rs.getString("created_at")),
                optional(rs, "started_at").map(Instant::parse),
                optional(rs, "finished_at").map(Instant::parse),
                optionalInt(rs, "exit_code"),
                optional(rs, "failure_reason"),
                optional(rs, "result_json"));
    }

    private static FinishedJob finishedJobRow(ResultSet rs) throws SQLException {
        return new FinishedJob(
                rs.getString("job_id"),
                rs.getString("bug_id"),
                JobKind.fromWire(rs.getString("kind")),
                optional(rs, "finished_at").map(Instant::parse),
                optional(rs, "worktree_path"));
    }

    private static CiRun ciRunRow(ResultSet rs) throws SQLException {
        long runId = rs.getLong("run_id");
        OptionalLong run = rs.wasNull() ? OptionalLong.empty() : OptionalLong.of(runId);
        return new CiRun(
                rs.getInt("pr_number"),
                rs.getString("head_sha"),
                run,
                optional(rs, "base_sha"),
                optional(rs, "status"),
                optional(rs, "conclusion"),
                optional(rs, "failed_jobs_json"),
                Instant.parse(rs.getString("observed_at")),
                optional(rs, "waiver_job_id"),
                optional(rs, "waived_jobs_json"));
    }

    private static Event eventRow(ResultSet rs) throws SQLException {
        return new Event(
                rs.getLong("id"),
                Instant.parse(rs.getString("ts")),
                optional(rs, "bug_id"),
                optional(rs, "job_id"),
                rs.getString("type"),
                optional(rs, "detail_json"));
    }

    private static DailyStats dailyStatsRow(ResultSet rs) throws SQLException {
        long tokens = rs.getLong("tokens_used");
        OptionalLong tokensUsed = rs.wasNull() ? OptionalLong.empty() : OptionalLong.of(tokens);
        double cost = rs.getDouble("cost_used");
        OptionalDouble costUsed = rs.wasNull() ? OptionalDouble.empty() : OptionalDouble.of(cost);
        return new DailyStats(
                LocalDate.parse(rs.getString("day")),
                rs.getInt("jobs_started"),
                tokensUsed,
                costUsed,
                optionalInt(rs, "turns_used"));
    }

    private static Optional<String> optional(ResultSet rs, String column) throws SQLException {
        return Optional.ofNullable(rs.getString(column));
    }

    private static OptionalInt optionalInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? OptionalInt.empty() : OptionalInt.of(value);
    }
}
