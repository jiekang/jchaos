package jchaos.publish;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.github.IssueSnapshot;
import jchaos.github.OpContext;
import jchaos.model.CandidateStatus;
import jchaos.store.Candidate;
import jchaos.store.Durability;
import jchaos.store.NewCandidate;
import jchaos.store.SqliteStateStore;
import jchaos.store.StoreBeans;
import jchaos.store.SyncKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PublisherTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2027-01-20T00:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path home;

    private SqliteStateStore store;
    private RecordingGitHubGateway gateway;
    private LabelMirror labelMirror;
    private Publisher publisher;
    private OpContext ctx;

    @BeforeEach
    void setUp() {
        store = SqliteStateStore.open(home.resolve(StoreBeans.DATABASE_FILE), CLOCK);
        gateway = new RecordingGitHubGateway();
        labelMirror = new LabelMirror(gateway);
        publisher = new Publisher(gateway, store, labelMirror);
        ctx = OpContext.none();
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    @Test
    void ensureCandidateIssueCreatesNewIssueAndUpdatesSqlite() {
        NewCandidate newCandidate = new NewCandidate("JDK-8212345", "Fix NPE", "0123456789abcdef0123456789abcdef01234567");
        store.run(Durability.NORMAL, writer -> writer.insertCandidate(newCandidate));

        Candidate candidate = store.candidate("JDK-8212345").orElseThrow();
        int issueNum = publisher.ensureCandidateIssue(ctx, candidate);

        assertThat(issueNum).isEqualTo(1);
        Candidate updated = store.candidate("JDK-8212345").orElseThrow();
        assertThat(updated.issueNumber()).isEqualTo(OptionalInt.of(1));
    }

    @Test
    void ensureCandidateIssueReturnsExistingIssueNumber() {
        Candidate candidate = new Candidate(
                "JDK-8212345",
                "Fix NPE",
                "0123456789abcdef0123456789abcdef01234567",
                false,
                Optional.empty(),
                Optional.empty(),
                CandidateStatus.DISCOVERED,
                OptionalInt.of(202),
                Optional.empty(),
                OptionalInt.empty(),
                0,
                0,
                Optional.empty(),
                Optional.empty(),
                Instant.now(),
                Instant.now());

        int issueNum = publisher.ensureCandidateIssue(ctx, candidate);
        assertThat(issueNum).isEqualTo(202);
    }

    @Test
    void ensureControlIssueCreatesIssueAndSavesSyncState() {
        IssueSnapshot result = publisher.ensureControlIssue(ctx);

        assertThat(result.number()).isEqualTo(1);
        assertThat(store.syncState(SyncKeys.CONTROL_ISSUE)).contains("1");
    }

    @Test
    void publishDailyScanSummaryCreatesIssueAndSavesSyncState() {
        Templates.DailyScanData data = new Templates.DailyScanData(
                LocalDate.of(2027, 1, 20),
                false,
                10,
                List.of(),
                List.of(),
                List.of(),
                0,
                0,
                0,
                0,
                0,
                Optional.empty(),
                Optional.empty());

        IssueSnapshot result = publisher.publishDailyScanSummary(ctx, data);

        assertThat(result.number()).isEqualTo(1);
        assertThat(store.syncState(SyncKeys.DAILY_ISSUE)).contains("1");
    }
}
