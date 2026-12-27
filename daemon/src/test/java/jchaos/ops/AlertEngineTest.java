package jchaos.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.fakes.TestConfig;
import jchaos.github.Labels;
import jchaos.github.OpContext;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.Ulid;
import jchaos.store.CandidatePatch;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.NewCandidate;
import jchaos.store.NewEvent;
import jchaos.store.NewJob;
import jchaos.store.SqliteStateStore;
import jchaos.store.StoreBeans;
import jchaos.store.SyncKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AlertEngineTest {

    private static final Instant NOW = Instant.parse("2027-01-20T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @TempDir
    Path home;

    private SqliteStateStore store;
    private RecordingGitHubGateway gateway;
    private AlertEngine alertEngine;
    private OpContext ctx;

    @BeforeEach
    void setUp() {
        store = SqliteStateStore.open(home.resolve(StoreBeans.DATABASE_FILE), CLOCK);
        gateway = new RecordingGitHubGateway();
        alertEngine = new AlertEngine(gateway, store, TestConfig.of(home), CLOCK);
        ctx = OpContext.none();
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    @Test
    void raiseAlertCreatesAlertIssueOnFirstAlertAndCommentsOnSubsequentAlerts() {
        int issueNum1 = alertEngine.raiseAlert(ctx, "rule_one", "first alert details", "dedupe:1");

        assertThat(issueNum1).isEqualTo(1);
        assertThat(store.syncState(SyncKeys.ALERT_ISSUE)).contains("1");
        assertThat(gateway.issues()).containsKey(1);
        assertThat(gateway.issues().get(1).title()).isEqualTo("[jchaos] ALERT");

        // Second alert comments on the existing issue
        int issueNum2 = alertEngine.raiseAlert(ctx, "rule_two", "second alert details", "dedupe:2");

        assertThat(issueNum2).isEqualTo(1);
        assertThat(gateway.comments()).containsKey(1);
        assertThat(gateway.comments().get(1)).hasSize(1);
        assertThat(gateway.comments().get(1).get(0).dedupeKey()).isEqualTo("dedupe:2");

        // Verify alert_raised events were written
        java.util.List<Event> alertEvents = store.eventsByType(EventTypes.ALERT_RAISED, 0, 10);
        assertThat(alertEvents).hasSize(2);
        assertThat(alertEvents.get(0).detailJson()).isPresent();
        assertThat(alertEvents.get(0).detailJson().get()).contains("rule_one");
        assertThat(alertEvents.get(1).detailJson().get()).contains("rule_two");
    }

    @Test
    void bobUnavailableStreakTriggersWhenStreakAtLeastThree() {
        store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.BOB_UNAVAILABLE_STREAK, "3"));

        alertEngine.checkBobUnavailableStreak(ctx);

        assertThat(gateway.issues()).hasSize(1);
        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isEqualTo(1);
    }

    @Test
    void scanStalledTriggersWhenNoScanCompletedIn36Hours() {
        store.run(Durability.NORMAL, writer -> {
            writer.putSyncState(SyncKeys.SCAN_SINCE, "2027-01-01");
            writer.putSyncState(SyncKeys.LAST_SCAN_OK, NOW.minus(Duration.ofHours(37)).toString());
        });

        alertEngine.checkScanStalled(ctx, NOW);

        assertThat(gateway.issues()).hasSize(1);
        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isEqualTo(1);
    }

    @Test
    void jobLostTwiceTriggersAlert() {
        Ulid ulid = new Ulid(CLOCK);
        String jobId = ulid.next();
        store.run(Durability.NORMAL, writer -> {
            NewJob job = new NewJob(jobId, "JDK-8212345", JobKind.AUTHOR, "fp");
            writer.insertJob(job);
            writer.transitionJob(jobId, JobState.QUEUED, jchaos.store.JobPatch.to(JobState.LOST).setAttempt(2));
        });

        alertEngine.checkJobLostTwice(ctx);

        assertThat(gateway.issues()).hasSize(1);
        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isEqualTo(1);
    }

    @Test
    void repeatedOomTriggersWhenMultipleCandidatesCrashWithOom() {
        store.appendEvent(NewEvent.of(EventTypes.CONTAINER_CRASH)
                .bug("JDK-8212345")
                .with("oom_killed", true));
        store.appendEvent(NewEvent.of(EventTypes.CONTAINER_CRASH)
                .bug("JDK-8212346")
                .with("oom_killed", true));

        alertEngine.checkRepeatedOom(ctx, NOW.minus(Duration.ofHours(24)));

        assertThat(gateway.issues()).hasSize(1);
        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isEqualTo(1);
    }

    @Test
    void repeatedOomIgnoresNonOomCrashesAndRepeatsOnOneCandidate() {
        store.appendEvent(NewEvent.of(EventTypes.CONTAINER_CRASH)
                .bug("JDK-8212345").with("oom_killed", true).with("exit_code", 137).with("failure_reason", "OOM_KILLED"));
        store.appendEvent(NewEvent.of(EventTypes.CONTAINER_CRASH)
                .bug("JDK-8212345").with("oom_killed", true).with("exit_code", 137).with("failure_reason", "OOM_KILLED"));
        store.appendEvent(NewEvent.of(EventTypes.CONTAINER_CRASH)
                .bug("JDK-8212346").with("oom_killed", false).with("exit_code", 1).with("failure_reason", "NON_ZERO_EXIT_1"));

        alertEngine.checkRepeatedOom(ctx, NOW.minus(Duration.ofHours(24)));

        assertThat(gateway.issues()).isEmpty();
        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isZero();
    }

    @Test
    void repeatedOomSeesCrashesBeyondTheOldestFiveHundred() {
        store.run(Durability.NORMAL, writer -> {
            for (int i = 1; i <= 500; i++) {
                writer.appendEvent(NewEvent.of(EventTypes.CONTAINER_CRASH)
                        .bug("JDK-" + (8000000 + i))
                        .with("oom_killed", false));
            }
            writer.appendEvent(NewEvent.of(EventTypes.CONTAINER_CRASH).bug("JDK-8212345").with("oom_killed", true));
            writer.appendEvent(NewEvent.of(EventTypes.CONTAINER_CRASH).bug("JDK-8212346").with("oom_killed", true));
        });

        alertEngine.checkRepeatedOom(ctx, NOW.minus(Duration.ofHours(24)));

        assertThat(gateway.issues()).hasSize(1);
        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isEqualTo(1);

        // a later evaluation, also by a restarted engine, raises nothing again
        alertEngine.checkRepeatedOom(ctx, NOW.minus(Duration.ofHours(24)));
        new AlertEngine(gateway, store, TestConfig.of(home), CLOCK).checkRepeatedOom(ctx, NOW.minus(Duration.ofHours(24)));
        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isEqualTo(1);
    }

    @Test
    void dbRebuiltSeesAnEventBeyondTheOldestTen() {
        // ten rebuilds that were alerted on long ago (their dedupe keys are recorded), then a new one
        store.run(Durability.NORMAL, writer -> {
            for (int i = 1; i <= 10; i++) {
                long id = writer.appendEvent(NewEvent.of(EventTypes.DB_REBUILT).with("reason", "old " + i));
                writer.appendEvent(NewEvent.of(EventTypes.ALERT_RAISED)
                        .with("rule", "db_rebuilt")
                        .with("issue", 1)
                        .with("dedupe", "db_rebuilt:" + id));
            }
        });
        long newest = store.appendEvent(NewEvent.of(EventTypes.DB_REBUILT).with("reason", "new"));

        alertEngine.checkDbRebuilt(ctx);

        assertThat(store.eventsByType(EventTypes.ALERT_RAISED, 0, 100))
                .filteredOn(e -> e.detailJson().orElse("").contains("\"db_rebuilt:" + newest + "\""))
                .hasSize(1);
        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isEqualTo(11);

        // a later evaluation, also by a restarted engine, raises nothing again
        alertEngine.checkDbRebuilt(ctx);
        new AlertEngine(gateway, store, TestConfig.of(home), CLOCK).checkDbRebuilt(ctx);
        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isEqualTo(11);
    }

    @Test
    void ciUnavailableTriggersAlertForFailedCandidate() {
        NewCandidate candidate = new NewCandidate("JDK-8212345", "Fix NPE", "0123456789abcdef0123456789abcdef01234567");
        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(candidate);
            writer.updateCandidate("JDK-8212345", Optional.empty(), CandidatePatch.create()
                    .setStatus(CandidateStatus.FAILED)
                    .setFailureReason("CI_UNAVAILABLE"));
        });

        alertEngine.checkCiUnavailable(ctx);

        assertThat(gateway.issues()).hasSize(1);
        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isEqualTo(1);
    }

    private void ciAssessUnavailable(Instant at, int pr) {
        SqliteStateStore writerStore =
                SqliteStateStore.open(home.resolve(StoreBeans.DATABASE_FILE), Clock.fixed(at, ZoneOffset.UTC));
        writerStore.appendEvent(NewEvent.of(EventTypes.CI_ASSESS_UNAVAILABLE)
                .bug("JDK-" + (8000000 + pr))
                .with("head_sha", "0123456789abcdef0123456789abcdef01234567")
                .with("run_id", 99)
                .with("pr_number", pr)
                .with("failure_reason", "RESULT_INVALID"));
        writerStore.close();
    }

    private void evaluateCiAssessUnavailable() {
        store = SqliteStateStore.open(home.resolve(StoreBeans.DATABASE_FILE), CLOCK);
        alertEngine = new AlertEngine(gateway, store, TestConfig.of(home), CLOCK);
        alertEngine.evaluateAll(ctx);
    }

    private long ciAssessUnavailableAlerts() {
        return store.eventsByType(EventTypes.ALERT_RAISED, 0, 100).stream()
                .filter(e -> e.detailJson().orElse("").contains("\"rule\":\"ci_assess_unavailable\""))
                .count();
    }

    @Test
    void ciAssessUnavailableForTwoPrsRaisesNoAlert() {
        store.close();
        ciAssessUnavailable(NOW.minus(Duration.ofHours(2)), 11);
        ciAssessUnavailable(NOW.minus(Duration.ofHours(1)), 12);

        evaluateCiAssessUnavailable();

        assertThat(ciAssessUnavailableAlerts()).isZero();
    }

    @Test
    void ciAssessUnavailableForThreePrsRaisesOneAlertOnTheTick() {
        store.close();
        ciAssessUnavailable(NOW.minus(Duration.ofHours(3)), 11);
        ciAssessUnavailable(NOW.minus(Duration.ofHours(2)), 12);
        ciAssessUnavailable(NOW.minus(Duration.ofHours(1)), 13);

        evaluateCiAssessUnavailable();
        alertEngine.evaluateAll(ctx);

        assertThat(ciAssessUnavailableAlerts()).isEqualTo(1);
        assertThat(gateway.issues()).hasSize(1);
    }

    @Test
    void ciAssessUnavailableThreeTimesForTheSamePrRaisesNoAlert() {
        store.close();
        ciAssessUnavailable(NOW.minus(Duration.ofHours(3)), 11);
        ciAssessUnavailable(NOW.minus(Duration.ofHours(2)), 11);
        ciAssessUnavailable(NOW.minus(Duration.ofHours(1)), 11);

        evaluateCiAssessUnavailable();

        assertThat(ciAssessUnavailableAlerts()).isZero();
    }

    @Test
    void ciAssessUnavailableOlderThan24HoursDoesNotCount() {
        store.close();
        ciAssessUnavailable(NOW.minus(Duration.ofHours(25)), 11);
        ciAssessUnavailable(NOW.minus(Duration.ofHours(2)), 12);
        ciAssessUnavailable(NOW.minus(Duration.ofHours(1)), 13);

        evaluateCiAssessUnavailable();

        assertThat(ciAssessUnavailableAlerts()).isZero();
    }

    @Test
    void dbRebuiltTriggersAlert() {
        store.appendEvent(NewEvent.of(EventTypes.DB_REBUILT).with("reason", "corruption"));

        alertEngine.checkDbRebuilt(ctx);

        assertThat(gateway.issues()).hasSize(1);
        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isEqualTo(1);
    }

    @Test
    void missingRequiredLabelsTriggersAlert() {
        gateway.removeLabel(Labels.CPU_SECURITY);

        alertEngine.checkMissingRequiredLabels(ctx);

        assertThat(gateway.issues()).hasSize(1);
        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isEqualTo(1);
    }

    @Test
    void gitHubUnreachableTriggersAlertAfter15Minutes() {
        store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.GITHUB_UNREACHABLE_SINCE, NOW.toString()));

        alertEngine.checkGitHubUnreachable(ctx, NOW.plus(Duration.ofMinutes(14)));
        assertThat(gateway.issues()).isEmpty();

        alertEngine.checkGitHubUnreachable(ctx, NOW.plus(Duration.ofMinutes(16)));

        assertThat(gateway.issues()).hasSize(1);
        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isEqualTo(1);
    }

    @Test
    void gitHubUnreachableRaisesNothingOnceTheOutageIsOver() {
        // an old outage left an event behind, but the key is gone: GitHub answers again
        store.appendEvent(NewEvent.of(EventTypes.GITHUB_UNREACHABLE).with("since", NOW.minusSeconds(7200).toString()));

        alertEngine.checkGitHubUnreachable(ctx, NOW.plus(Duration.ofHours(2)));

        assertThat(gateway.issues()).isEmpty();
    }

    @Test
    void theSameAlertIsRaisedOnlyOnceAcrossEvaluationsAndRestarts() {
        store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.BOB_UNAVAILABLE_STREAK, "3"));

        alertEngine.evaluateAll(ctx);
        alertEngine.evaluateAll(ctx);
        AlertEngine restarted = new AlertEngine(gateway, store, TestConfig.of(home), CLOCK);
        restarted.evaluateAll(ctx);

        assertThat(store.eventsByType(EventTypes.ALERT_RAISED, 0, 100))
                .filteredOn(e -> e.detailJson().orElse("").contains("bob_unavailable_streak"))
                .hasSize(1);
    }

    @Test
    void releaseVerificationFailedAndTagConflictTriggerAlerts() {
        store.appendEvent(NewEvent.of(EventTypes.VERIFICATION_FAILED)
                .bug("jdk-11.0.35-ga")
                .with("reason", "VERSION_MISMATCH"));
        store.appendEvent(NewEvent.of(EventTypes.TAG_CONFLICT)
                .bug("jdk-11.0.35-ga")
                .with("reason", "tag already exists"));

        alertEngine.checkReleaseAlerts(ctx);

        assertThat(gateway.issues()).hasSize(1);
        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isEqualTo(2);
    }

    @Test
    void releaseAlertsSeeEventsBeyondTheOldestTen() {
        for (int i = 1; i <= 12; i++) {
            store.appendEvent(NewEvent.of(EventTypes.VERIFICATION_FAILED).bug("jdk-11.0." + i + "-ga"));
        }

        alertEngine.checkReleaseAlerts(ctx);

        assertThat(store.eventsByType(EventTypes.ALERT_RAISED, 0, 100)).hasSize(12);
        assertThat(store.eventsByType(EventTypes.ALERT_RAISED, 0, 100).get(11).detailJson().orElse(""))
                .contains("jdk-11.0.12-ga");

        // A later evaluation, also by a restarted engine, raises nothing again.
        alertEngine.checkReleaseAlerts(ctx);
        new AlertEngine(gateway, store, TestConfig.of(home), CLOCK).checkReleaseAlerts(ctx);
        assertThat(store.eventsByType(EventTypes.ALERT_RAISED, 0, 100)).hasSize(12);
    }

    @Test
    void releaseAlertsReadEveryPageOfEvents() {
        store.run(Durability.NORMAL, writer -> {
            for (int i = 1; i <= 501; i++) {
                writer.appendEvent(NewEvent.of(EventTypes.TAG_CONFLICT).bug("jdk-11.0." + i + "-ga"));
            }
        });

        alertEngine.checkReleaseAlerts(ctx);

        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isEqualTo(501);
    }

    @Test
    void upstreamForcePushTriggersAlert() {
        store.appendEvent(NewEvent.of(EventTypes.ALERT_RAISED)
                .with("rule", "force_push_detected")
                .with("message", "Non-ancestor tip"));

        alertEngine.checkUpstreamForcePush(ctx);

        assertThat(gateway.issues()).hasSize(1);
        // 1 original event + 1 raised alert event
        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isEqualTo(2);
    }

    @Test
    void upstreamForcePushSeesAnEventBeyondTheOldestFiveHundred() {
        store.run(Durability.NORMAL, writer -> {
            for (int i = 1; i <= 500; i++) {
                writer.appendEvent(NewEvent.of(EventTypes.ALERT_RAISED).with("rule", "other_rule").with("issue", 1));
            }
            writer.appendEvent(NewEvent.of(EventTypes.ALERT_RAISED)
                    .with("rule", "force_push_detected")
                    .with("message", "Non-ancestor tip"));
        });

        alertEngine.checkUpstreamForcePush(ctx);

        assertThat(gateway.issues()).hasSize(1);
        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isEqualTo(502);

        // a later evaluation, also by a restarted engine, raises nothing again
        alertEngine.checkUpstreamForcePush(ctx);
        new AlertEngine(gateway, store, TestConfig.of(home), CLOCK).checkUpstreamForcePush(ctx);
        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isEqualTo(502);
    }

    @Test
    void upstreamForcePushAlertDoesNotRaiseItselfAgain() {
        store.appendEvent(NewEvent.of(EventTypes.ALERT_RAISED)
                .with("rule", "force_push_detected")
                .with("message", "Non-ancestor tip"));

        alertEngine.checkUpstreamForcePush(ctx);
        alertEngine.checkUpstreamForcePush(ctx);
        new AlertEngine(gateway, store, TestConfig.of(home), CLOCK).checkUpstreamForcePush(ctx);

        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isEqualTo(2);
    }

    @Test
    void evaluateAllRunsAllAlertChecks() {
        store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.BOB_UNAVAILABLE_STREAK, "3"));

        alertEngine.evaluateAll(ctx);

        assertThat(gateway.issues()).hasSize(1);
        assertThat(store.countEvents(EventTypes.ALERT_RAISED, NOW.minusSeconds(60))).isGreaterThanOrEqualTo(1);
    }
}
