package jchaos.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.fakes.TestConfig;
import jchaos.github.OpContext;
import jchaos.publish.Templates;
import jchaos.store.Durability;
import jchaos.store.EventTypes;
import jchaos.store.NewCandidate;
import jchaos.store.NewEvent;
import jchaos.store.SqliteStateStore;
import jchaos.store.StoreBeans;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DailyReportGeneratorTest {

    private static final LocalDate DAY = LocalDate.of(2027, 1, 20);
    private static final Instant NOW = DAY.atStartOfDay(ZoneOffset.UTC).plusSeconds(3600).toInstant();
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @TempDir
    Path home;

    private SqliteStateStore store;
    private RecordingGitHubGateway gateway;
    private DailyReportGenerator generator;
    private OpContext ctx;

    @BeforeEach
    void setUp() {
        store = SqliteStateStore.open(home.resolve(StoreBeans.DATABASE_FILE), CLOCK);
        gateway = new RecordingGitHubGateway();
        generator = new DailyReportGenerator(store, gateway, TestConfig.of(home), CLOCK);
        ctx = OpContext.none();
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    @Test
    void computeReportDataAggregatesDailyStatsAndEvents() {
        store.run(Durability.NORMAL, writer -> {
            writer.countJobStarted(DAY);
            writer.addUsage(DAY, OptionalLong.of(50000L), OptionalDouble.of(5.25), OptionalInt.of(20));
        });

        store.appendEvent(NewEvent.of(EventTypes.SCAN_COMPLETED));
        store.appendEvent(NewEvent.of(EventTypes.JOB_SUCCEEDED));
        store.appendEvent(NewEvent.of(EventTypes.PR_OPENED));
        store.appendEvent(NewEvent.of(EventTypes.PR_MERGED));
        store.appendEvent(NewEvent.of(EventTypes.TRIAGE_VERDICT).with("outcome", "ACCEPT").with("security", true));

        Templates.DailyReportData data = generator.computeReportData(DAY);

        assertThat(data.jobsStarted()).isEqualTo(1);
        assertThat(data.tokensUsed()).isEqualTo(50000L);
        assertThat(data.costUsed()).isEqualTo(5.25);
        assertThat(data.turnsUsed()).isEqualTo(20);
        assertThat(data.scansCompleted()).isEqualTo(1);
        assertThat(data.jobsSucceeded()).isEqualTo(1);
        assertThat(data.prsOpened()).isEqualTo(1);
        assertThat(data.prsMerged()).isEqualTo(1);
        assertThat(data.triageAccepted()).isEqualTo(1);
        assertThat(data.triageSecurity()).isEqualTo(1);
    }

    @Test
    void computeReportDataCoversExactlyOneUtcDay() {
        Instant before = DAY.atStartOfDay(ZoneOffset.UTC).minusSeconds(1).toInstant();
        Instant after = DAY.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        store.close();
        store = SqliteStateStore.open(home.resolve(StoreBeans.DATABASE_FILE), Clock.fixed(before, ZoneOffset.UTC));
        store.appendEvent(NewEvent.of(EventTypes.JOB_SUCCEEDED));
        store.appendEvent(NewEvent.of(EventTypes.TRIAGE_VERDICT).with("outcome", "ACCEPT"));
        store.close();
        store = SqliteStateStore.open(home.resolve(StoreBeans.DATABASE_FILE), CLOCK);
        store.appendEvent(NewEvent.of(EventTypes.JOB_SUCCEEDED));
        store.appendEvent(NewEvent.of(EventTypes.TRIAGE_VERDICT).with("outcome", "EXCLUDE"));
        store.close();
        store = SqliteStateStore.open(home.resolve(StoreBeans.DATABASE_FILE), Clock.fixed(after, ZoneOffset.UTC));
        store.appendEvent(NewEvent.of(EventTypes.JOB_SUCCEEDED));
        store.appendEvent(NewEvent.of(EventTypes.TRIAGE_VERDICT).with("outcome", "ACCEPT"));
        generator = new DailyReportGenerator(store, gateway, TestConfig.of(home), CLOCK);

        Templates.DailyReportData data = generator.computeReportData(DAY);

        assertThat(data.jobsSucceeded()).isEqualTo(1);
        assertThat(data.triageAccepted()).isZero();
        assertThat(data.triageExcluded()).isEqualTo(1);
    }

    @Test
    void generateAndPublishCommentsOnThatDaysScanIssue() {
        int scanIssue = gateway.ensureIssueByTitle(ctx, "[stage] [jchaos] Daily scan 2027-01-20", "scan body", java.util.Set.of())
                .value()
                .number();
        gateway.ensureIssueByTitle(ctx, "[stage] [jchaos] Daily scan 2027-01-21", "other day", java.util.Set.of());

        Templates.DailyReportData data = generator.generateAndPublish(ctx, DAY);

        assertThat(data).isNotNull();
        assertThat(gateway.comments()).containsOnlyKeys(scanIssue);
        assertThat(gateway.comments().get(scanIssue)).hasSize(1);
        assertThat(gateway.comments().get(scanIssue).get(0).dedupeKey()).isEqualTo("daily_report:2027-01-20");
    }

    @Test
    void generateAndPublishCreatesNewIssueIfThatDayHasNoScanIssue() {
        Templates.DailyReportData data = generator.generateAndPublish(ctx, DAY);

        assertThat(data).isNotNull();
        assertThat(gateway.issues()).containsKey(1);
        assertThat(gateway.issues().get(1).title()).isEqualTo("[stage] [jchaos] Daily report 2027-01-20");
    }

    @Test
    void generateAndPublishInProductionModeUsesProductionTitle() {
        DailyReportGenerator prodGen = new DailyReportGenerator(
                store,
                gateway,
                TestConfig.of(home, Map.of("jchaos.mode", "production")),
                CLOCK);

        Templates.DailyReportData data = prodGen.generateAndPublish(ctx, DAY);

        assertThat(data).isNotNull();
        assertThat(gateway.issues().get(1).title()).isEqualTo("[jchaos] Daily report 2027-01-20");
    }
}
