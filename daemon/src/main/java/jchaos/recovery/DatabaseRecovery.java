package jchaos.recovery;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import jchaos.github.GitHubGateway;
import jchaos.github.IssueSnapshot;
import jchaos.github.Labels;
import jchaos.github.Markers;
import jchaos.github.PullSnapshot;
import jchaos.model.CandidateStatus;
import jchaos.store.CandidatePatch;
import jchaos.store.Durability;
import jchaos.store.EventTypes;
import jchaos.store.NewCandidate;
import jchaos.store.NewEvent;
import jchaos.store.ReadOnlyState;
import jchaos.store.StateStore;
import jchaos.store.StoreBeans;
import jchaos.store.StoreException;
import org.jboss.logging.Logger;

/**
 * Recovery step 2: the integrity check of {@code state.db} and, if the database is unusable, the rebuild of
 * {@code candidates} from GitHub (architecture 3.4.3).
 *
 * <p>Two phases, because the {@link StateStore} bean opens (and creates) the database on first use. {@link
 * #moveAsideIfUnusable} runs before anything opens it: it moves the file, its {@code -wal} and its {@code -shm} to
 * {@code state.db.corrupt-<epoch>*}, and leaves a marker file. A database that is missing altogether gets the marker
 * too (the file was lost, or this is a first start, which finds nothing to rebuild and raises no alert). The store then
 * creates a fresh database, and {@link #rebuildCandidates} fills {@code candidates} from the {@code jchaos:v1} markers
 * of the {@code backport} issues. The marker file makes the rebuild survive a crash between the two phases.
 *
 * <p>The rebuild is best effort. {@code bug_id} and {@code upstream_commit} come from the issue marker, {@code title}
 * and {@code security} (the {@code cpu-security} label) and {@code issue_number} from the issue, {@code status} from its
 * {@code status:*} label, and {@code branch} and {@code pr_number} from the open PR with the same marker. The triage
 * rationale, the prerequisites, the jobs (and so the attempt counts) and the earlier events are lost.
 */
public final class DatabaseRecovery {

    /** The file that says a rebuild is still to do. */
    public static final String REBUILD_MARKER = "state.db.rebuild-pending";

    /** The content of {@link #REBUILD_MARKER} when the database file was missing, not corrupt. */
    private static final String MISSING = "missing";

    private static final Logger LOG = Logger.getLogger(DatabaseRecovery.class);
    private static final String TITLE_PREFIX = "[backport] ";

    private DatabaseRecovery() {}

    /**
     * Runs {@code PRAGMA integrity_check} on the database read-only and, when it fails or the file cannot be read as
     * a database, moves it aside. When there is no database file, it only leaves the rebuild marker. Call it before
     * the {@link StateStore} is first used, holding the instance lock.
     *
     * @return whether the database was moved aside by this call
     */
    public static boolean moveAsideIfUnusable(Path home, Clock clock) {
        Path database = home.resolve(StoreBeans.DATABASE_FILE);
        if (!Files.isRegularFile(database)) {
            try {
                Files.writeString(home.resolve(REBUILD_MARKER), MISSING);
            } catch (IOException e) {
                throw new UncheckedIOException("cannot leave the rebuild marker", e);
            }
            return false;
        }
        boolean unusable;
        try (ReadOnlyState state = ReadOnlyState.open(database)) {
            unusable = !state.integrityProblems().isEmpty();
        } catch (StoreException e) {
            unusable = true;
        }
        if (!unusable) {
            return false;
        }
        long stamp = clock.instant().getEpochSecond();
        try {
            for (String suffix : List.of("", "-wal", "-shm")) {
                Path file = home.resolve(StoreBeans.DATABASE_FILE + suffix);
                if (Files.isRegularFile(file)) {
                    Files.move(file, home.resolve(StoreBeans.DATABASE_FILE + ".corrupt-" + stamp + suffix),
                            StandardCopyOption.REPLACE_EXISTING);
                }
            }
            Files.writeString(home.resolve(REBUILD_MARKER), Long.toString(stamp));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot move the unusable database aside", e);
        }
        return true;
    }

    /** Whether {@link #moveAsideIfUnusable} left a rebuild to do. */
    public static boolean rebuildPending(Path home) {
        return Files.isRegularFile(home.resolve(REBUILD_MARKER));
    }

    /**
     * Rebuilds {@code candidates} from GitHub, writes the {@code db_rebuilt} event (the alert engine raises the alert
     * from it) and removes the marker file. A missing database that finds no candidate (a first start) writes no event.
     *
     * @return the number of candidates rebuilt
     */
    public static int rebuildCandidates(Path home, StateStore store, GitHubGateway gateway) {
        boolean missing = readMarker(home).map(MISSING::equals).orElse(false);
        List<IssueSnapshot> issues = gateway.backportIssues(Optional.empty(), Optional.empty())
                .value()
                .orElse(List.of());
        List<PullSnapshot> pulls = gateway.openBackportPulls(Optional.empty()).value().orElse(List.of());
        int[] rebuilt = {0};
        store.run(Durability.FULL, writer -> {
            for (IssueSnapshot issue : issues) {
                if (!(issue.marker().orElse(null) instanceof Markers.BackportMarker marker)) {
                    continue;
                }
                if (!writer.insertCandidate(new NewCandidate(marker.bugId(), titleOf(issue.title(), marker), marker.commit()))) {
                    continue; // two issues with one marker: the older one wins
                }
                CandidatePatch patch = CandidatePatch.create()
                        .setIssueNumber(issue.number())
                        .setSecurity(issue.labels().contains(Labels.CPU_SECURITY))
                        .setStatus(statusOf(issue));
                pulls.stream()
                        .filter(pull -> pull.marker().filter(marker::equals).isPresent())
                        .findFirst()
                        .ifPresent(pull -> patch.setBranch(pull.headRef()).setPrNumber(pull.number()));
                writer.updateCandidate(marker.bugId(), Optional.empty(), patch);
                rebuilt[0]++;
            }
            if (!missing || rebuilt[0] > 0) {
                writer.appendEvent(NewEvent.of(EventTypes.DB_REBUILT).with("candidates", rebuilt[0]));
            }
        });
        try {
            Files.deleteIfExists(home.resolve(REBUILD_MARKER));
        } catch (IOException e) {
            LOG.warnf("cannot remove %s: %s", REBUILD_MARKER, e.getClass().getSimpleName());
        }
        return rebuilt[0];
    }

    private static Optional<String> readMarker(Path home) {
        try {
            return Optional.of(Files.readString(home.resolve(REBUILD_MARKER)).strip());
        } catch (IOException e) {
            return Optional.empty();
        }
    }


    private static String titleOf(String issueTitle, Markers.BackportMarker marker) {
        String prefix = TITLE_PREFIX + marker.bugId() + ": ";
        return issueTitle.startsWith(prefix) ? issueTitle.substring(prefix.length()) : issueTitle;
    }

    private static CandidateStatus statusOf(IssueSnapshot issue) {
        return issue.labels().stream()
                .map(CandidateStatus::fromLabel)
                .flatMap(Optional::stream)
                .findFirst()
                .orElse(CandidateStatus.DISCOVERED);
    }
}
