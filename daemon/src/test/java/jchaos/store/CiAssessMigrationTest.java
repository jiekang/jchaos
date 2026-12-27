package jchaos.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code V2__ci_assess.sql} (architecture 14.1.1) applied on a V1 database that already holds data. */
class CiAssessMigrationTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2027-01-19T02:00:00Z"), ZoneOffset.UTC);
    private static final String SHA = "a".repeat(40);
    private static final String TS = "2027-01-01T00:00:00Z";

    @TempDir
    Path dir;

    private String url() {
        return "jdbc:sqlite:" + dir.resolve("state.db");
    }

    private void migrateTo(String target) {
        Flyway.configure()
                .dataSource(url(), null, null)
                .locations("classpath:db/migration")
                .target(target)
                .load()
                .migrate();
    }

    private static void insertJob(Statement s, String id, String bug, String kind, String state, String fingerprint)
            throws SQLException {
        s.executeUpdate("INSERT INTO jobs (job_id, bug_id, kind, trigger_fingerprint, state, attempt, container_id, "
                + "worktree_path, lease_until, not_before, created_at, started_at, finished_at, exit_code, "
                + "failure_reason, result_json) VALUES ('" + id + "', '" + bug + "', '" + kind + "', '" + fingerprint
                + "', '" + state + "', 2, 'c-" + id + "', '/w/" + id + "', '" + TS + "', '" + TS + "', '" + TS + "', '"
                + TS + "', '" + TS + "', 0, 'r-" + id + "', '{\"id\":\"" + id + "\"}')");
    }

    private static List<String> rows(Connection db, String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Statement s = db.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            int columns = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                StringBuilder row = new StringBuilder();
                for (int i = 1; i <= columns; i++) {
                    row.append(i > 1 ? "|" : "").append(rs.getString(i));
                }
                out.add(row.toString());
            }
        }
        return out;
    }

    @Test
    void appliesOnAV1DatabaseWithDataAndKeepsEveryRow() throws SQLException {
        migrateTo("1");
        List<String> before;
        try (Connection db = DriverManager.getConnection(url()); Statement s = db.createStatement()) {
            assertThat(rows(db, "SELECT name FROM pragma_table_info('ci_runs')")).doesNotContain("waiver_job_id");
            assertThatThrownBy(() -> insertJob(s, "J0", "JDK-8000001", "ci-assess", "QUEUED", "x"))
                    .as("V1 does not accept the kind")
                    .isInstanceOf(SQLException.class);
            insertJob(s, "J1", "JDK-8000001", "triage", "SUCCEEDED", "t1");
            insertJob(s, "J2", "JDK-8000001", "author", "SUCCEEDED", "t2");
            insertJob(s, "J3", "JDK-8000001", "review", "FAILED", "t3");
            insertJob(s, "J4", "JDK-8000001", "fix", "RUNNING", "t4");
            insertJob(s, "J5", "jdk-11.0.34-ga", "release", "QUEUED", "t5");
            s.executeUpdate("INSERT INTO ci_runs (pr_number, head_sha, run_id, base_sha, status, conclusion, "
                    + "failed_jobs_json, observed_at) VALUES (12, '" + SHA + "', 99, '" + "b".repeat(40)
                    + "', 'completed', 'failure', '[\"test-linux\"]', '" + TS + "')");
            s.executeUpdate("INSERT INTO sync_state (key, value) VALUES ('k', 'v')");
            before = rows(db, "SELECT job_id, bug_id, kind, trigger_fingerprint, state, attempt, container_id, "
                    + "worktree_path, lease_until, not_before, created_at, started_at, finished_at, exit_code, "
                    + "failure_reason, result_json FROM jobs ORDER BY job_id");
        }
        assertThat(before).hasSize(5);

        SqliteStateStore store = SqliteStateStore.open(dir.resolve("state.db"), CLOCK);
        try (Connection db = DriverManager.getConnection(url())) {
            assertThat(rows(db, "SELECT job_id, bug_id, kind, trigger_fingerprint, state, attempt, container_id, "
                    + "worktree_path, lease_until, not_before, created_at, started_at, finished_at, exit_code, "
                    + "failure_reason, result_json FROM jobs ORDER BY job_id")).isEqualTo(before);
            assertThat(rows(db, "SELECT version FROM flyway_schema_history WHERE success = 1 ORDER BY installed_rank"))
                    .containsExactly("1", "2", "3");
            assertThat(rows(db, "SELECT pr_number, head_sha, run_id, status, conclusion, failed_jobs_json, "
                            + "waiver_job_id, waived_jobs_json FROM ci_runs"))
                    .containsExactly("12|" + SHA + "|99|completed|failure|[\"test-linux\"]|null|null");
            assertThat(rows(db, "SELECT value FROM sync_state WHERE key = 'k'")).containsExactly("v");

            // the store reads the old row with an empty waiver and the old job with its data
            assertThat(store.ciRun(12, SHA)).hasValueSatisfying(r -> {
                assertThat(r.waiverJobId()).isEmpty();
                assertThat(r.waivedJobsJson()).isEmpty();
            });
            assertThat(store.job("J4")).hasValueSatisfying(j -> assertThat(j.attempt()).isEqualTo(2));
        } finally {
            store.close();
        }
    }

    @Test
    void theRebuiltJobsTableKeepsTheColumnsConstraintsAndIndexesOfV1() throws SQLException {
        migrateTo("1");
        List<String> v1Columns;
        List<String> v1Indexes;
        try (Connection db = DriverManager.getConnection(url())) {
            v1Columns = rows(db, "SELECT name, type, \"notnull\", dflt_value, pk FROM pragma_table_info('jobs')");
            v1Indexes = rows(db, "SELECT name, \"unique\", partial FROM pragma_index_list('jobs') "
                    + "WHERE origin = 'c' ORDER BY name");
        }
        migrateTo("2");
        try (Connection db = DriverManager.getConnection(url()); Statement s = db.createStatement()) {
            assertThat(rows(db, "SELECT name, type, \"notnull\", dflt_value, pk FROM pragma_table_info('jobs')"))
                    .isEqualTo(v1Columns);
            assertThat(rows(db, "SELECT name, \"unique\", partial FROM pragma_index_list('jobs') "
                            + "WHERE origin = 'c' ORDER BY name"))
                    .isEqualTo(v1Indexes)
                    .containsExactly("jobs_one_active|1|1", "jobs_state|0|0");
            assertThat(rows(db, "SELECT strict FROM pragma_table_list WHERE name = 'jobs'")).containsExactly("1");
            assertThat(rows(db, "SELECT name FROM pragma_table_info('ci_runs')"))
                    .containsExactly("pr_number", "head_sha", "run_id", "base_sha", "status", "conclusion",
                            "failed_jobs_json", "observed_at", "waiver_job_id", "waived_jobs_json");

            insertJob(s, "A1", "JDK-8000002", "ci-assess", "QUEUED", "12+" + SHA + "+99");
            // the other V1 constraints still hold
            assertThatThrownBy(() -> insertJob(s, "A2", "JDK-8000002", "ci-assess", "QUEUED", "other"))
                    .as("one active job per (bug, kind)")
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> insertJob(s, "A3", "JDK-8000002", "ci-assess", "SUCCEEDED", "12+" + SHA + "+99"))
                    .as("unique trigger fingerprint")
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> insertJob(s, "A4", "JDK-8000003", "ci_assess", "QUEUED", "z"))
                    .as("only the documented kind spelling")
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> insertJob(s, "A5", "JDK-8000003", "fix", "BROKEN", "z"))
                    .as("state check")
                    .isInstanceOf(SQLException.class);
        }
    }
}
