package jchaos.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.fakes.TestConfig;
import jchaos.github.GitHubUnavailableException;
import jchaos.github.IssueSnapshot;
import jchaos.store.Durability;
import jchaos.store.SqliteStateStore;
import jchaos.store.StoreBeans;
import jchaos.store.SyncKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AlertTickTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2027-01-20T12:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path home;

    private SqliteStateStore store;

    @BeforeEach
    void setUp() {
        store = SqliteStateStore.open(home.resolve(StoreBeans.DATABASE_FILE), CLOCK);
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    @Test
    void aTickEvaluatesTheRulesAndRaisesAnAlertThatIsDue() {
        RecordingGitHubGateway gateway = new RecordingGitHubGateway();
        store.run(Durability.NORMAL, w -> w.putSyncState(SyncKeys.GITHUB_UNREACHABLE_SINCE, "2027-01-20T11:00:00Z"));

        new AlertTick(new AlertEngine(gateway, store, TestConfig.of(home), CLOCK)).tick();

        assertThat(gateway.issues().values()).extracting(IssueSnapshot::title).contains("[jchaos] ALERT");
    }

    @Test
    void aTickSurvivesAnUnreachableGitHub() {
        RecordingGitHubGateway unreachable = new RecordingGitHubGateway() {
            @Override
            public Optional<IssueSnapshot> findIssueByTitle(String title) {
                throw new GitHubUnavailableException("GitHub is down", null);
            }
        };
        store.run(Durability.NORMAL, w -> w.putSyncState(SyncKeys.GITHUB_UNREACHABLE_SINCE, "2027-01-20T11:00:00Z"));

        assertThatCode(() -> new AlertTick(new AlertEngine(unreachable, store, TestConfig.of(home), CLOCK)).tick())
                .doesNotThrowAnyException();
    }
}
