package jchaos.recovery;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Set;
import jchaos.fakes.MutableClock;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.github.Labels;
import jchaos.github.Markers;
import jchaos.github.OpContext;
import jchaos.model.CandidateStatus;
import jchaos.store.Candidate;
import jchaos.store.EventTypes;
import jchaos.store.SqliteStateStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** WP6.1, recovery step 2: the integrity check, the move-aside and the rebuild of {@code candidates} from GitHub. */
class DatabaseRecoveryTest {

    private static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";

    @TempDir
    Path home;

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-02T12:00:00Z"));

    @Test
    void aHealthyDatabaseIsLeftAlone() {
        SqliteStateStore.open(home.resolve("state.db"), clock).close();

        assertThat(DatabaseRecovery.moveAsideIfUnusable(home, clock)).isFalse();
        assertThat(home.resolve("state.db")).exists();
        assertThat(DatabaseRecovery.rebuildPending(home)).isFalse();
    }

    @Test
    void aMissingDatabaseLeavesAMarkerAndIsRebuiltFromGitHub() {
        assertThat(DatabaseRecovery.moveAsideIfUnusable(home, clock)).isFalse();
        assertThat(DatabaseRecovery.rebuildPending(home)).isTrue();

        RecordingGitHubGateway gateway = new RecordingGitHubGateway();
        var marker = new Markers.BackportMarker("JDK-8000001", COMMIT);
        gateway.ensureIssue(
                OpContext.bug("JDK-8000001"),
                marker,
                "[backport] JDK-8000001: Fix the leak",
                "body",
                Set.of(Labels.BACKPORT, CandidateStatus.REVIEWING.label()));

        try (SqliteStateStore store = SqliteStateStore.open(home.resolve("state.db"), clock)) {
            assertThat(DatabaseRecovery.rebuildCandidates(home, store, gateway)).isEqualTo(1);
            assertThat(store.candidate("JDK-8000001").orElseThrow().status()).isEqualTo(CandidateStatus.REVIEWING);
            assertThat(store.eventsByType(EventTypes.DB_REBUILT, 0, 10)).hasSize(1);
            assertThat(DatabaseRecovery.rebuildPending(home)).isFalse();
        }
    }

    @Test
    void aFirstStartWithNothingOnGitHubRaisesNoRebuildEvent() {
        DatabaseRecovery.moveAsideIfUnusable(home, clock);

        try (SqliteStateStore store = SqliteStateStore.open(home.resolve("state.db"), clock)) {
            assertThat(DatabaseRecovery.rebuildCandidates(home, store, new RecordingGitHubGateway())).isZero();
            assertThat(store.eventsByType(EventTypes.DB_REBUILT, 0, 10)).isEmpty();
            assertThat(DatabaseRecovery.rebuildPending(home)).isFalse();
        }
    }

    @Test
    void anUnusableDatabaseIsMovedAsideWithItsWalAndAMarkerIsLeft() throws IOException {
        Files.writeString(home.resolve("state.db"), "this is not a database, not even close to one");
        Files.writeString(home.resolve("state.db-wal"), "wal");

        assertThat(DatabaseRecovery.moveAsideIfUnusable(home, clock)).isTrue();

        long stamp = clock.instant().getEpochSecond();
        assertThat(home.resolve("state.db")).doesNotExist();
        assertThat(home.resolve("state.db-wal")).doesNotExist();
        assertThat(home.resolve("state.db.corrupt-" + stamp)).exists();
        assertThat(home.resolve("state.db.corrupt-" + stamp + "-wal")).exists();
        assertThat(DatabaseRecovery.rebuildPending(home)).isTrue();
    }

    @Test
    void candidatesAreRebuiltFromTheMarkersOfTheBackportIssues() throws IOException {
        Files.writeString(home.resolve("state.db"), "garbage garbage garbage garbage");
        DatabaseRecovery.moveAsideIfUnusable(home, clock);
        RecordingGitHubGateway gateway = new RecordingGitHubGateway();
        var marker = new Markers.BackportMarker("JDK-8000001", COMMIT);
        int issue = gateway.ensureIssue(
                        OpContext.bug("JDK-8000001"),
                        marker,
                        "[backport] JDK-8000001: Fix the leak",
                        "body",
                        Set.of(Labels.BACKPORT, Labels.CPU_SECURITY, CandidateStatus.REVIEWING.label()))
                .value()
                .number();
        int pr = gateway.ensurePull(OpContext.bug("JDK-8000001"), marker, "backport/JDK-8000001-fix", "Backport", Markers.render(marker))
                .value()
                .number();
        // an issue without a backport marker is not a candidate
        gateway.ensureIssueByTitle(OpContext.bug("x"), "[jchaos] Control", "no marker", Set.of(Labels.BACKPORT));

        try (SqliteStateStore store = SqliteStateStore.open(home.resolve("state.db"), clock)) {
            int rebuilt = DatabaseRecovery.rebuildCandidates(home, store, gateway);

            assertThat(rebuilt).isEqualTo(1);
            Candidate candidate = store.candidate("JDK-8000001").orElseThrow();
            assertThat(candidate.title()).isEqualTo("Fix the leak");
            assertThat(candidate.upstreamCommit()).isEqualTo(COMMIT);
            assertThat(candidate.security()).isTrue();
            assertThat(candidate.status()).isEqualTo(CandidateStatus.REVIEWING);
            assertThat(candidate.issueNumber()).hasValue(issue);
            assertThat(candidate.prNumber()).hasValue(pr);
            assertThat(candidate.branch()).contains("backport/JDK-8000001-fix");
            assertThat(store.eventsByType(EventTypes.DB_REBUILT, 0, 10)).hasSize(1);
            assertThat(DatabaseRecovery.rebuildPending(home)).isFalse();
        }
    }
}
