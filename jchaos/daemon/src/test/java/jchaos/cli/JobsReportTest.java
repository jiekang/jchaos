package jchaos.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.store.Durability;
import jchaos.store.JobPatch;
import jchaos.store.NewJob;
import jchaos.store.SqliteStateStore;
import jchaos.store.StateStore;
import jchaos.store.StoreBeans;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code jchaosctl jobs} lists running, queued and recent jobs from the database, read-only (P1-02). */
class JobsReportTest {

    private static final Instant NOW = Instant.parse("2026-03-01T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @TempDir
    Path home;

    @Test
    void withoutADatabaseNothingIsListed() {
        assertThat(JobsReport.render(home)).containsExactly("database: not created yet");
        assertThat(home.resolve(StoreBeans.DATABASE_FILE)).doesNotExist();
    }

    @Test
    void anEmptyDatabaseListsThreeEmptySections() {
        SqliteStateStore.open(home.resolve(StoreBeans.DATABASE_FILE), CLOCK).close();

        assertThat(JobsReport.render(home)).containsExactly("running: 0", "queued: 0", "recent: 0");
    }

    @Test
    void listsRunningQueuedAndRecentJobs() {
        try (StateStore store = SqliteStateStore.open(home.resolve(StoreBeans.DATABASE_FILE), CLOCK)) {
            store.run(Durability.NORMAL, w -> {
                w.insertJob(new NewJob("J1", "JDK-8000001", JobKind.AUTHOR, "fp1"));
                w.insertJob(new NewJob("J2", "JDK-8000002", JobKind.TRIAGE, "fp2"));
                w.insertJob(new NewJob("J3", "JDK-8000003", JobKind.FIX, "fp3"));
            });
            store.run(Durability.FULL, w -> w.transitionJob("J1", JobState.QUEUED, JobPatch.to(JobState.RUNNING)));
            store.run(Durability.FULL, w -> w.transitionJob("J3", JobState.QUEUED, JobPatch.to(JobState.RUNNING)));
            store.run(
                    Durability.FULL,
                    w -> w.transitionJob(
                            "J3",
                            JobState.RUNNING,
                            JobPatch.to(JobState.FAILED).setFailureReason("TIMEOUT").setFinishedAt(NOW)));
        }

        List<String> lines = JobsReport.render(home);

        assertThat(lines)
                .containsExactly(
                        "running: 1",
                        "  J1 JDK-8000001 author RUNNING attempt 1",
                        "queued: 1",
                        "  J2 JDK-8000002 triage QUEUED attempt 1",
                        "recent: 1",
                        "  J3 JDK-8000003 fix FAILED attempt 1 finished 2026-03-01T12:00:00Z reason TIMEOUT");
    }

    @Test
    void anUnreadableDatabaseIsReportedNotThrown() throws Exception {
        Files.writeString(home.resolve(StoreBeans.DATABASE_FILE), "this is not a database");

        List<String> lines = JobsReport.render(home);

        assertThat(lines).hasSize(1);
        assertThat(lines.get(0)).startsWith("database: unreadable");
    }
}
