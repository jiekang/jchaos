package jchaos.publish;

import static org.assertj.core.api.Assertions.assertThat;

import io.quarkus.scheduler.ScheduledExecution;
import io.quarkus.scheduler.SkippedExecution;
import io.quarkus.scheduler.Trigger;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import jchaos.fakes.MutableClock;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.fakes.TestConfig;
import jchaos.github.Created;
import jchaos.github.GitHubUnavailableException;
import jchaos.github.IssueSnapshot;
import jchaos.github.IssueUpdate;
import jchaos.github.Labels;
import jchaos.github.Markers;
import jchaos.github.OpContext;
import jchaos.github.RateLimitedException;
import jchaos.model.CandidateStatus;
import jchaos.model.TriageVerdict;
import jchaos.ops.DailyReportGenerator;
import jchaos.store.CandidatePatch;
import jchaos.store.Durability;
import jchaos.store.EventTypes;
import jchaos.store.NewCandidate;
import jchaos.store.NewEvent;
import jchaos.store.SqliteStateStore;
import jchaos.store.StoreBeans;
import jchaos.store.SyncKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PublicationLoopTest {

    private static final String BUG = "JDK-8212345";
    private static final String OTHER = "JDK-8212346";
    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";

    /** A GitHub that fails on demand: every call that reaches it counts, and throws while {@code failing}. */
    private static final class FlakyGitHub extends RecordingGitHubGateway {
        boolean failing;
        Predicate<String> failOnTitle = title -> false;
        Instant rateLimitedUntil;
        int calls;
        Runnable beforeCall = () -> {};

        private void gate(String what) {
            beforeCall.run();
            calls++;
            if (rateLimitedUntil != null) {
                throw new RateLimitedException(rateLimitedUntil);
            }
            if (failing) {
                throw new GitHubUnavailableException("GitHub is down: " + what, null);
            }
        }

        @Override
        public Set<String> labels() {
            gate("labels");
            return super.labels();
        }

        @Override
        public Created<String> ensureLabel(OpContext ctx, String name) {
            gate("ensureLabel");
            return super.ensureLabel(ctx, name);
        }

        @Override
        public Created<IssueSnapshot> ensureIssueByTitle(OpContext ctx, String title, String body, Set<String> labels) {
            gate("ensureIssueByTitle");
            return super.ensureIssueByTitle(ctx, title, body, labels);
        }

        @Override
        public Created<IssueSnapshot> ensureIssue(
                OpContext ctx, Markers.Marker marker, String title, String body, Set<String> labels) {
            gate("ensureIssue");
            if (failOnTitle.test(title)) {
                throw new GitHubUnavailableException("GitHub is down for " + title, null);
            }
            return super.ensureIssue(ctx, marker, title, body, labels);
        }

        @Override
        public IssueSnapshot updateIssue(OpContext ctx, int number, IssueUpdate update) {
            gate("updateIssue");
            return super.updateIssue(ctx, number, update);
        }

        @Override
        public void setIssueLabels(OpContext ctx, int number, Set<String> labels) {
            gate("setIssueLabels");
            super.setIssueLabels(ctx, number, labels);
        }

        @Override
        public Created<Long> ensureComment(OpContext ctx, int number, String dedupeKey, String body) {
            gate("ensureComment");
            return super.ensureComment(ctx, number, dedupeKey, body);
        }

        @Override
        public Optional<IssueSnapshot> findIssueByTitle(String title) {
            gate("findIssueByTitle");
            return super.findIssueByTitle(title);
        }
    }

    @TempDir
    Path home;

    private MutableClock clock;
    private SqliteStateStore store;
    private FlakyGitHub github;
    private PublicationLoop loop;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2027-01-20T10:00:00Z"));
        store = SqliteStateStore.open(home.resolve(StoreBeans.DATABASE_FILE), clock);
        github = new FlakyGitHub();
        loop = newLoop();
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    private PublicationLoop newLoop() {
        var config = TestConfig.of(home, Map.of("jchaos.mode", "stage"));
        LabelMirror labelMirror = new LabelMirror(github);
        return new PublicationLoop(
                new Publisher(github, store, labelMirror),
                github,
                store,
                labelMirror,
                new DailyReportGenerator(store, github, config, clock),
                config,
                clock);
    }

    private void insert(String bugId) {
        store.run(Durability.NORMAL, writer -> writer.insertCandidate(new NewCandidate(bugId, "Fix " + bugId, SHA)));
    }

    private void patch(String bugId, CandidatePatch patch) {
        store.run(Durability.NORMAL, writer -> writer.updateCandidate(bugId, Optional.empty(), patch));
    }

    private void accept(String bugId) {
        patch(bugId, CandidatePatch.create().setTriage(TriageVerdict.ACCEPT, "Looks right.").setStatus(CandidateStatus.STAGED));
    }

    private void scanCompleted(int commits) {
        store.appendEvent(NewEvent.of(EventTypes.SCAN_COMPLETED).with("commits", commits).with("skipped", 0).with("duplicates", 0));
    }

    private int events(String type) {
        return store.eventsByType(type, 0, 1000).size();
    }

    // ---- bootstrap

    @Test
    void bootstrapCreatesTheMissingLabelsAndTheControlIssue() {
        github.removeLabel(Labels.BACKPORT);

        assertThat(loop.bootstrap()).isTrue();

        assertThat(github.labels()).contains(Labels.BACKPORT);
        assertThat(github.issues().values()).extracting(IssueSnapshot::title).containsExactly(Templates.controlIssueTitle());
        assertThat(store.syncState(SyncKeys.CONTROL_ISSUE)).contains("1");
    }

    @Test
    void bootstrapNeverThrowsAndTheTickRepeatsIt() {
        github.failing = true;

        assertThat(loop.bootstrap()).isFalse();
        loop.tick();
        assertThat(github.issues()).isEmpty();

        github.failing = false;
        loop.tick();

        assertThat(github.issues().values()).extracting(IssueSnapshot::title).contains(Templates.controlIssueTitle());
    }

    // ---- candidates

    @Test
    void aCandidateGetsItsIssueAndLabelsAndASecondPassCallsGitHubNoMore() {
        insert(BUG);
        loop.tick();

        assertThat(github.issues().values()).extracting(IssueSnapshot::title).anyMatch(t -> t.contains(BUG));
        assertThat(store.candidate(BUG).orElseThrow().issueNumber()).isPresent();
        assertThat(store.syncState(SyncKeys.published(BUG))).isPresent();

        int calls = github.calls;
        loop.tick();

        assertThat(github.calls).as("nothing changed, so nothing is published").isEqualTo(calls);
    }

    @Test
    void aChangeOfStatusUpdatesTheLabelsAndATerminalStatusClosesTheIssue() {
        insert(BUG);
        loop.tick();
        int issue = store.candidate(BUG).orElseThrow().issueNumber().orElseThrow();

        accept(BUG);
        loop.tick();

        assertThat(github.issues().get(issue).labels()).contains("status:staged");
        assertThat(github.issues().get(issue).open()).isTrue();
        assertThat(github.issues().get(issue).body()).contains("Looks right.");

        patch(BUG, CandidatePatch.status(CandidateStatus.EXCLUDED));
        loop.tick();

        assertThat(github.issues().get(issue).labels()).contains("status:excluded");
        assertThat(github.issues().get(issue).open()).isFalse();
    }

    @Test
    void aCrashBetweenTheGitHubCallAndTheSignatureIsRepairedWithoutADuplicateIssue() {
        insert(BUG);
        loop.tick();
        int issue = store.candidate(BUG).orElseThrow().issueNumber().orElseThrow();
        store.run(Durability.NORMAL, writer -> writer.removeSyncState(SyncKeys.published(BUG)));

        loop.tick();

        assertThat(github.issues().values()).filteredOn(i -> i.title().contains(BUG)).hasSize(1);
        assertThat(store.candidate(BUG).orElseThrow().issueNumber()).hasValue(issue);
        assertThat(store.syncState(SyncKeys.published(BUG))).isPresent();
    }

    @Test
    void aRestartedDaemonPublishesNothingTwice() {
        insert(BUG);
        loop.tick();
        int calls = github.calls;

        newLoop().tick();

        assertThat(github.calls - calls).as("only the bootstrap of the new loop reads GitHub").isLessThanOrEqualTo(3);
        assertThat(github.issues().values()).filteredOn(i -> i.title().contains(BUG)).hasSize(1);
    }

    // ---- failures

    @Test
    void anOutageIsRecordedOnceAndClearedByTheFirstPassThatSucceeds() {
        insert(BUG);
        loop.tick();
        accept(BUG);

        github.failing = true;
        loop.tick();
        loop.tick();

        assertThat(store.syncState(SyncKeys.GITHUB_UNREACHABLE_SINCE)).contains("2027-01-20T10:00:00Z");
        assertThat(events(EventTypes.GITHUB_UNREACHABLE)).isEqualTo(1);
        assertThat(store.syncState(SyncKeys.published(BUG))).as("the failed pass left the old signature").isPresent();

        clock.advance(Duration.ofMinutes(20));
        github.failing = false;
        loop.tick();

        assertThat(store.syncState(SyncKeys.GITHUB_UNREACHABLE_SINCE)).isEmpty();
        assertThat(events(EventTypes.GITHUB_UNREACHABLE)).isEqualTo(1);
        int issue = store.candidate(BUG).orElseThrow().issueNumber().orElseThrow();
        assertThat(github.issues().get(issue).labels()).contains("status:staged");
    }

    @Test
    void oneFailingCandidateDoesNotBlockTheOthers() {
        insert(BUG);
        insert(OTHER);
        github.failOnTitle = title -> title.contains(BUG);

        loop.tick();

        assertThat(github.issues().values()).extracting(IssueSnapshot::title).anyMatch(t -> t.contains(OTHER));
        assertThat(store.syncState(SyncKeys.published(BUG))).isEmpty();
        assertThat(store.syncState(SyncKeys.published(OTHER))).isPresent();
        assertThat(store.syncState(SyncKeys.GITHUB_UNREACHABLE_SINCE)).as("some calls worked: no outage").isEmpty();

        github.failOnTitle = title -> false;
        loop.tick();

        assertThat(store.syncState(SyncKeys.published(BUG))).isPresent();
    }

    @Test
    void aPassStopsAfterThreeFailuresInARow() {
        for (int i = 0; i < 10; i++) {
            insert("JDK-82123" + (10 + i));
        }
        loop.tick();
        github.failing = true;
        for (int i = 0; i < 10; i++) {
            patch("JDK-82123" + (10 + i), CandidatePatch.status(CandidateStatus.EXCLUDED));
        }
        int before = github.calls;

        loop.tick();

        assertThat(github.calls - before).as("a dead GitHub costs three calls, not ten").isLessThanOrEqualTo(3);
    }

    @Test
    void aRateLimitStopsThePassAndIsRecordedOnceNotAsAnOutage() {
        insert(BUG);
        github.rateLimitedUntil = Instant.parse("2027-01-20T11:00:00Z");

        loop.tick();
        loop.tick();

        assertThat(events(EventTypes.RATE_LIMITED)).isEqualTo(1);
        assertThat(events(EventTypes.GITHUB_UNREACHABLE)).isZero();
        assertThat(store.syncState(SyncKeys.GITHUB_UNREACHABLE_SINCE)).isEmpty();
    }

    // ---- daily scan summary

    @Test
    void theDailySummaryIsPostedOncePerCompletedScan() {
        insert(BUG);
        scanCompleted(4);
        loop.tick();

        String title = Templates.dailyScanTitle(java.time.LocalDate.of(2027, 1, 20), true);
        IssueSnapshot summary = github.findIssueByTitle(title).orElseThrow();
        assertThat(summary.body()).contains("**Commits scanned:** 4").contains(BUG).contains("**Triage pending:** 1");
        assertThat(store.syncState(SyncKeys.SUMMARISED_SCAN)).isPresent();

        int updates = github.issueUpdates().size();
        loop.tick();
        assertThat(github.issueUpdates()).hasSize(updates);

        accept(BUG);
        clock.advance(Duration.ofHours(1));
        scanCompleted(5);
        loop.tick();

        assertThat(github.issues().values()).filteredOn(i -> i.title().equals(title)).hasSize(1);
    }

    @Test
    void theDailySummaryNamesTheNextScheduledReleaseThatHasNoRecord() {
        scanCompleted(4);
        loop.tick();

        String title = Templates.dailyScanTitle(java.time.LocalDate.of(2027, 1, 20), true);
        assertThat(github.findIssueByTitle(title).orElseThrow().body())
                .contains("* **Tag:** `jdk-11.0.35-ga`")
                .contains("* **Date:** 2027-02-16")
                .doesNotContain("No upcoming release scheduled.");
    }

    @Test
    void theDailySummarySkipsAReleaseThatHasARecord() {
        store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.release("jdk-11.0.35-ga"), "{}"));
        scanCompleted(4);
        loop.tick();

        String title = Templates.dailyScanTitle(java.time.LocalDate.of(2027, 1, 20), true);
        assertThat(github.findIssueByTitle(title).orElseThrow().body())
                .contains("* **Tag:** `jdk-11.0.37-ga`")
                .contains("* **Date:** 2027-04-20");
    }

    @Test
    void theDailySummaryClosesPreviousDailySummaries() {
        scanCompleted(4);
        loop.tick();

        String day1Title = Templates.dailyScanTitle(java.time.LocalDate.of(2027, 1, 20), true);
        IssueSnapshot day1Summary = github.findIssueByTitle(day1Title).orElseThrow();
        assertThat(day1Summary.open()).isTrue();

        clock.advance(Duration.ofDays(1));
        scanCompleted(6);
        loop.tick();

        String day2Title = Templates.dailyScanTitle(java.time.LocalDate.of(2027, 1, 21), true);
        IssueSnapshot day2Summary = github.findIssueByTitle(day2Title).orElseThrow();
        assertThat(day2Summary.open()).isTrue();

        IssueSnapshot day1Updated = github.findIssueByTitle(day1Title).orElseThrow();
        assertThat(day1Updated.open()).isFalse();
    }

    // ---- progress comments

    private void event(NewEvent event) {
        store.appendEvent(event);
    }

    private List<String> bodies(int number) {
        return github.comments().getOrDefault(number, List.of()).stream()
                .filter(c -> c.dedupeKey().startsWith("progress:"))
                .map(c -> c.body())
                .toList();
    }

    @Test
    void theEventsOfACandidateAreOneTimelineCommentOnItsIssue() {
        insert(BUG);
        loop.tick();
        int issue = store.candidate(BUG).orElseThrow().issueNumber().orElseThrow();
        event(NewEvent.of(EventTypes.JOB_STARTED).bug(BUG).with("kind", "triage").with("attempt", 1));
        event(NewEvent.of(EventTypes.TRIAGE_VERDICT).bug(BUG).with("outcome", "ACCEPT").with("security", true));
        event(NewEvent.of(EventTypes.STATUS_CHANGED).bug(BUG).with("from", "new").with("to", "staged").with("reason", "triage_accept"));
        event(NewEvent.of(EventTypes.INTENT).bug(BUG).with("action", "ensure_issue"));

        loop.tick();

        assertThat(bodies(issue)).singleElement().satisfies(body -> {
            assertThat(body).startsWith("### jchaos progress");
            assertThat(body).contains("`triage` job started (attempt 1)");
            assertThat(body).contains("Triage verdict: **ACCEPT** (security)");
            assertThat(body).contains("Status: `new` → `staged` (triage_accept)");
            assertThat(body).doesNotContain("ensure_issue");
        });
        assertThat(store.syncState(SyncKeys.PROGRESS_CURSOR)).isPresent();

        int calls = github.calls;
        loop.tick();

        assertThat(github.calls).as("nothing new, so nothing is posted").isEqualTo(calls);
        assertThat(bodies(issue)).hasSize(1);
    }

    @Test
    void theEventsOfThePrPhaseAreAlsoPostedOnThePr() {
        insert(BUG);
        loop.tick();
        int issue = store.candidate(BUG).orElseThrow().issueNumber().orElseThrow();
        patch(BUG, CandidatePatch.create().setPrNumber(77));
        event(NewEvent.of(EventTypes.PR_OPENED).bug(BUG).with("branch", "backport/JDK-8212345-x").with("pr", 77).with("head_sha", SHA));
        event(NewEvent.of(EventTypes.JOB_STARTED).bug(BUG).with("kind", "review").with("attempt", 1));
        event(NewEvent.of(EventTypes.GATE_EVALUATED).bug(BUG).with("head_sha", SHA)
                .with("G1", "pass").with("G2", "pass").with("G3", "fail").with("G4", "fail").with("G5", "pass"));
        event(NewEvent.of(EventTypes.PR_MERGED).bug(BUG).with("merge_commit", SHA).with("pr_number", 77));

        loop.tick();

        assertThat(bodies(issue)).singleElement().satisfies(body -> {
            assertThat(body).contains("Opened PR #77").contains("`review` job started").contains("Merged as `0123456`");
            assertThat(body).doesNotContain("Merge gates");
        });
        assertThat(bodies(77)).singleElement().satisfies(body -> {
            assertThat(body).contains("`review` job started").contains("Merge gates for `0123456`: G1 pass, G2 pass, G3 fail")
                    .contains("Merged as `0123456`");
            assertThat(body).doesNotContain("Opened PR");
        });
    }

    @Test
    void textFromAnAgentIsSanitizedAndKeptOnOneLine() {
        insert(BUG);
        loop.tick();
        int issue = store.candidate(BUG).orElseThrow().issueNumber().orElseThrow();
        event(NewEvent.of(EventTypes.JOB_FAILED).bug(BUG).with("kind", "author").with("failure_reason", "ping @someone\nsee #12 " + "x".repeat(400)));

        loop.tick();

        assertThat(bodies(issue)).singleElement().satisfies(body -> {
            assertThat(body).doesNotContain("@someone").doesNotContain("#12").contains("…");
            assertThat(body.lines().filter(l -> l.startsWith("* ")).count()).isEqualTo(1);
        });
    }

    @Test
    void aFailedPostIsRepeatedWithoutADuplicate() {
        insert(BUG);
        insert(OTHER);
        loop.tick();
        int issue = store.candidate(BUG).orElseThrow().issueNumber().orElseThrow();
        int other = store.candidate(OTHER).orElseThrow().issueNumber().orElseThrow();
        long cursor = store.syncState(SyncKeys.PROGRESS_CURSOR).map(Long::parseLong).orElse(0L);
        event(NewEvent.of(EventTypes.JOB_STARTED).bug(BUG).with("kind", "triage").with("attempt", 1));
        event(NewEvent.of(EventTypes.JOB_STARTED).bug(OTHER).with("kind", "triage").with("attempt", 1));
        github.failing = true;

        loop.tick();

        assertThat(store.syncState(SyncKeys.PROGRESS_CURSOR).map(Long::parseLong).orElse(0L)).isEqualTo(cursor);

        github.failing = false;
        loop.tick();
        loop.tick();

        assertThat(bodies(issue)).hasSize(1);
        assertThat(bodies(other)).hasSize(1);
    }

    @Test
    void theHistoryBeforeTheFirstPassIsNotPosted() {
        insert(BUG);
        event(NewEvent.of(EventTypes.JOB_STARTED).bug(BUG).with("kind", "triage").with("attempt", 1));

        loop.tick();
        loop.tick();

        int issue = store.candidate(BUG).orElseThrow().issueNumber().orElseThrow();
        assertThat(bodies(issue)).isEmpty();
        assertThat(store.syncState(SyncKeys.PROGRESS_CURSOR)).contains(String.valueOf(store.lastEventId()));
    }

    @Test
    void anEventOfACandidateWithoutAnIssueWaitsForTheIssue() {
        insert(BUG);
        github.failOnTitle = title -> title.contains(BUG);
        loop.tick();
        event(NewEvent.of(EventTypes.JOB_STARTED).bug(BUG).with("kind", "triage").with("attempt", 1));

        loop.tick();

        assertThat(github.comments()).isEmpty();
        assertThat(store.syncState(SyncKeys.PROGRESS_CURSOR).map(Long::parseLong).orElse(0L))
                .as("the event is not consumed")
                .isLessThan(store.eventsByType(EventTypes.JOB_STARTED, 0, 10).get(0).id());

        github.failOnTitle = title -> false;
        loop.tick();

        int issue = store.candidate(BUG).orElseThrow().issueNumber().orElseThrow();
        assertThat(bodies(issue)).singleElement().satisfies(body -> assertThat(body).contains("`triage` job started"));
    }

    // ---- daily report

    @Test
    void theFirstPassEverPostsNoReportAndStartsTheCount() {
        loop.tick();

        assertThat(store.syncState(SyncKeys.LAST_REPORT_DATE)).contains("2027-01-19");
        assertThat(github.comments()).isEmpty();
    }

    @Test
    void theReportOfTheDayBeforeIsPostedOnceAsACommentOnThatDaysSummary() {
        scanCompleted(4);
        loop.tick();
        int summary = github.findIssueByTitle(Templates.dailyScanTitle(java.time.LocalDate.of(2027, 1, 20), true))
                .orElseThrow()
                .number();

        clock.advance(Duration.ofHours(14).plusMinutes(5)); // 2027-01-21T00:05Z
        loop.tick();
        loop.tick();

        assertThat(github.comments().get(summary)).singleElement().satisfies(c -> {
            assertThat(c.dedupeKey()).isEqualTo("daily_report:2027-01-20");
            assertThat(c.body()).contains("**Scans completed:** 1");
        });
        assertThat(store.syncState(SyncKeys.LAST_REPORT_DATE)).contains("2027-01-20");
    }

    @Test
    void afterDowntimeOverSeveralMidnightsOnlyTheLatestMissedDayIsReported() {
        loop.tick();
        clock.advance(Duration.ofDays(3)); // 2027-01-23T10:00Z

        loop.tick();

        assertThat(store.syncState(SyncKeys.LAST_REPORT_DATE)).contains("2027-01-22");
        assertThat(github.issues().values())
                .extracting(IssueSnapshot::title)
                .filteredOn(t -> t.contains("2027-01-2"))
                .containsExactly(Templates.dailyReportTitle(java.time.LocalDate.of(2027, 1, 22), true));
    }

    @Test
    void aFailedReportIsRetriedByTheNextPass() {
        loop.tick();
        clock.advance(Duration.ofDays(1));
        github.failing = true;
        loop.tick();
        assertThat(store.syncState(SyncKeys.LAST_REPORT_DATE)).contains("2027-01-19");

        github.failing = false;
        loop.tick();

        assertThat(store.syncState(SyncKeys.LAST_REPORT_DATE)).contains("2027-01-20");
    }

    // ---- skipped ticks

    private static SkippedExecution skipped(String triggerId) {
        Trigger trigger = new Trigger() {
            @Override
            public String getId() {
                return triggerId;
            }

            @Override
            public Instant getNextFireTime() {
                return null;
            }

            @Override
            public Instant getPreviousFireTime() {
                return null;
            }

            @Override
            public boolean isOverdue() {
                return false;
            }
        };
        return new SkippedExecution(new ScheduledExecution() {
            @Override
            public Trigger getTrigger() {
                return trigger;
            }

            @Override
            public Instant getFireTime() {
                return Instant.parse("2027-01-20T10:01:30Z");
            }

            @Override
            public Instant getScheduledFireTime() {
                return Instant.parse("2027-01-20T10:01:30Z");
            }
        });
    }

    @Test
    void aTickSkippedWhileAPassRunsIsLoggedAtWarnWithTheDurationOfThatPass() throws Exception {
        List<LogRecord> records = new CopyOnWriteArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        java.util.logging.Logger logger = java.util.logging.Logger.getLogger(PublicationLoop.class.getName());
        logger.addHandler(handler);
        CountDownLatch inPass = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        github.beforeCall = () -> {
            inPass.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        Thread pass = new Thread(loop::tick);
        try {
            pass.start();
            assertThat(inPass.await(30, TimeUnit.SECONDS)).isTrue();
            clock.advance(Duration.ofSeconds(90));

            loop.onSkippedTick(skipped("some-other-job"));
            assertThat(records).as("the skipped tick of another job").isEmpty();
            loop.onSkippedTick(skipped(PublicationLoop.TICK_IDENTITY));
            loop.onSkippedTick(skipped(PublicationLoop.TICK_IDENTITY));

            assertThat(records).hasSize(2).allSatisfy(r -> {
                assertThat(r.getLevel()).isEqualTo(Level.WARNING);
                assertThat(new org.jboss.logmanager.formatters.PatternFormatter("%m").format((org.jboss.logmanager.ExtLogRecord) r))
                        .contains("publication tick skipped")
                        .contains("(90 s so far)");
            });
        } finally {
            release.countDown();
            pass.join(30_000);
            logger.removeHandler(handler);
        }
    }
}
