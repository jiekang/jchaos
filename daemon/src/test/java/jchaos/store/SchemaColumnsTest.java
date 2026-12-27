package jchaos.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.RecordComponent;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The row records and the patch columns name the columns of the migrated schema (architecture 14.1). A renamed or
 * missing column fails here, not at run time.
 */
class SchemaColumnsTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path dir;

    @Test
    void rowRecordsHaveExactlyTheColumnsOfTheirTables() throws SQLException {
        Path database = dir.resolve("state.db");
        SqliteStateStore store = SqliteStateStore.open(database, CLOCK);
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + database)) {
            assertThat(recordColumns(Candidate.class)).isEqualTo(tableColumns(db, "candidates"));
            assertThat(recordColumns(CandidatePrerequisite.class)).isEqualTo(tableColumns(db, "candidate_prerequisites"));
            // swept_at is read only through StateReader.succeededJobsToSweep: the Job record does not carry it
            Set<String> jobColumns = tableColumns(db, "jobs");
            jobColumns.remove("swept_at");
            assertThat(recordColumns(Job.class)).isEqualTo(jobColumns);
            assertThat(recordColumns(CiRun.class)).isEqualTo(tableColumns(db, "ci_runs"));
            assertThat(recordColumns(Event.class)).isEqualTo(tableColumns(db, "events"));
            assertThat(recordColumns(DailyStats.class)).isEqualTo(tableColumns(db, "daily_stats"));
        } finally {
            store.close();
        }
    }

    @Test
    void patchColumnsAreColumnsOfTheirTables() throws SQLException {
        Path database = dir.resolve("state.db");
        SqliteStateStore store = SqliteStateStore.open(database, CLOCK);
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + database)) {
            assertThat(enumColumns(JobPatch.Column.values())).isSubsetOf(tableColumns(db, "jobs"));
            assertThat(enumColumns(CandidatePatch.Column.values())).isSubsetOf(tableColumns(db, "candidates"));
        } finally {
            store.close();
        }
    }

    /** Record component names in snake_case, as the SQL columns are named. */
    private static Set<String> recordColumns(Class<?> record) {
        Set<String> names = new TreeSet<>();
        for (RecordComponent component : record.getRecordComponents()) {
            names.add(component.getName().replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT));
        }
        return names;
    }

    /** Enum constants as the writer names them in SQL ({@code column.name().toLowerCase()}, see SqliteWriter). */
    private static Set<String> enumColumns(Enum<?>[] constants) {
        Set<String> names = new TreeSet<>();
        for (Enum<?> constant : constants) {
            names.add(constant.name().toLowerCase(Locale.ROOT));
        }
        return names;
    }

    private static Set<String> tableColumns(Connection db, String table) throws SQLException {
        Set<String> names = new TreeSet<>();
        try (PreparedStatement statement = db.prepareStatement("SELECT name FROM pragma_table_info(?)")) {
            statement.setString(1, table);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    names.add(rows.getString(1));
                }
            }
        }
        return names;
    }
}
