package jchaos.watch;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import jchaos.config.EnvSecrets;
import jchaos.config.JchaosConfig;
import jchaos.fakes.MutableClock;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.fakes.TestConfig;
import jchaos.gate.CiTracker;
import jchaos.git.GitMirrorManager;
import jchaos.git.MirrorManager;
import jchaos.github.DefaultGitHubGateway;
import jchaos.github.Labels;
import jchaos.github.PullSnapshot;
import jchaos.github.ReviewSnapshot;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.TriageVerdict;
import jchaos.store.Candidate;
import jchaos.store.CandidatePatch;
import jchaos.store.CiRun;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.Intent;
import jchaos.store.Job;
import jchaos.store.JobPatch;
import jchaos.store.NewCandidate;
import jchaos.store.NewEvent;
import jchaos.store.NewJob;
import jchaos.store.SqliteStateStore;
import jchaos.store.SyncKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LedgerWatcherTest {

    private static final Instant T0 = Instant.parse("2026-12-02T12:00:00Z");

    @TempDir
    Path home;

    private WireMockServer wireMock;
    private SqliteStateStore store;
    private JchaosConfig config;
    private EnvSecrets secrets;
    private MutableClock clock;
    private DefaultGitHubGateway gateway;
    private LedgerWatcher watcher;

    @BeforeEach
    void setUp() {
        wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        wireMock.start();

        clock = new MutableClock(T0);
        store = SqliteStateStore.open(home.resolve("state.db"), clock);

        config = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "stage"));

        secrets = new EnvSecrets(Map.of("GITHUB_API_KEY", "ghp_abc", "BOB_API_KEY", "bob_abc"));

        gateway = new DefaultGitHubGateway(
                config,
                secrets,
                store,
                clock,
                URI.create(wireMock.baseUrl()),
                java.net.http.HttpClient.newHttpClient(),
                java.time.Duration.ofSeconds(5),
                java.time.Duration.ZERO,
                d -> {});

        watcher = new LedgerWatcher(store, gateway, config, clock);
    }

    @AfterEach
    void tearDown() {
        if (wireMock != null) {
            wireMock.stop();
        }
        if (store != null) {
            store.close();
        }
    }

    private void stubControlIssueNotFound() {
        wireMock.stubFor(get(urlPathEqualTo("/repos/jiekang/jchaos/issues"))
                .withQueryParam("state", equalTo("all"))
                .withQueryParam("sort", equalTo("created"))
                .withQueryParam("direction", equalTo("desc"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("[]")));
    }

    private void stubControlIssue(int number, boolean paused) {
        String labelsJson = paused ? "[{\"name\": \"jchaos-paused\"}]" : "[]";
        wireMock.stubFor(get(urlPathEqualTo("/repos/jiekang/jchaos/issues"))
                .withQueryParam("state", equalTo("all"))
                .withQueryParam("sort", equalTo("created"))
                .withQueryParam("direction", equalTo("desc"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody(String.format("""
                                [
                                  {
                                    "number": %d,
                                    "title": "[jchaos] Control",
                                    "body": "Control issue",
                                    "state": "open",
                                    "labels": %s,
                                    "updated_at": "2026-12-02T10:00:00Z"
                                  }
                                ]
                                """, number, labelsJson))));

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues/" + number))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody(String.format("""
                                {
                                  "number": %d,
                                  "title": "[jchaos] Control",
                                  "body": "Control issue",
                                  "state": "open",
                                  "labels": %s,
                                  "updated_at": "2026-12-02T10:00:00Z"
                                }
                                """, number, labelsJson))));
    }

    private void stubIssuesNotModified() {
        wireMock.stubFor(get(urlPathEqualTo("/repos/jiekang/jchaos/issues"))
                .withQueryParam("labels", equalTo("backport"))
                .withQueryParam("state", equalTo("all"))
                .willReturn(aResponse().withStatus(304)));
    }

    private void stubIssues(String body) {
        wireMock.stubFor(get(urlPathEqualTo("/repos/jiekang/jchaos/issues"))
                .withQueryParam("labels", equalTo("backport"))
                .withQueryParam("state", equalTo("all"))
                .willReturn(aResponse().withStatus(200).withHeader("ETag", "\"etag_issues\"").withBody(body)));
    }

    private void stubPullsNotModified() {
        wireMock.stubFor(get(urlPathEqualTo("/repos/jiekang/jchaos/pulls"))
                .withQueryParam("state", equalTo("open"))
                .willReturn(aResponse().withStatus(304)));
    }

    @Test
    void testHeartbeatAndWatermarkAdvanceWith304() {
        stubControlIssueNotFound();
        stubIssuesNotModified();
        stubPullsNotModified();

        watcher.tick();

        // Heartbeat verification
        Optional<String> lastWatchOk = store.syncState(SyncKeys.LAST_WATCH_OK);
        Optional<String> lastHeartbeat = store.syncState("last_heartbeat_at");
        assertThat(lastWatchOk).contains(T0.toString());
        assertThat(lastHeartbeat).contains(T0.toString());

        // Watermark advance verification (T0 - 120s)
        Optional<String> watermark = store.syncState(SyncKeys.ISSUES_WATERMARK);
        assertThat(watermark).contains(T0.minusSeconds(120).toString());
    }

    @Test
    void testFailedCycleKeepsLastWatchOkStaleButRecordsHeartbeat() {
        // The first cycle completes and records last_watch_ok at T0.
        stubControlIssueNotFound();
        stubIssuesNotModified();
        stubPullsNotModified();
        watcher.tick();
        assertThat(store.syncState(SyncKeys.LAST_WATCH_OK)).contains(T0.toString());

        // The second cycle is rejected with 401: last_watch_ok stays at T0, last_heartbeat_at moves on, tick() does not throw.
        Instant later = T0.plusSeconds(60);
        clock.set(later);
        wireMock.resetAll();
        wireMock.stubFor(get(urlPathMatching("/repos/jiekang/jchaos/issues.*"))
                .willReturn(aResponse().withStatus(401).withBody("{\"message\":\"Bad credentials\"}")));
        watcher.tick();

        assertThat(store.syncState(SyncKeys.LAST_WATCH_OK)).contains(T0.toString());
        assertThat(store.syncState("last_heartbeat_at")).contains(later.toString());
    }

    @Test
    void testSystemLabelRevertWhenHumanTampers() {
        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate(
                    "JDK-1234567",
                    "A cool fix",
                    "0123456789abcdef0123456789abcdef01234567"
            ));
            writer.updateCandidate("JDK-1234567", Optional.empty(), jchaos.store.CandidatePatch.create().setIssueNumber(10));
        });

        stubControlIssueNotFound();
        stubPullsNotModified();

        // Stub backport issues returned with tampered labels (missing status:discovered)
        stubIssues("""
                [
                  {
                    "number": 10,
                    "title": "[backport] JDK-1234567: A cool fix",
                    "body": "desc",
                    "state": "open",
                    "labels": [{"name": "backport"}],
                    "updated_at": "2026-12-02T10:00:00Z"
                  }
                ]
                """);

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues/10"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("""
                                {
                                  "number": 10,
                                  "title": "[backport] JDK-1234567: A cool fix",
                                  "body": "desc",
                                  "state": "open",
                                  "labels": [{"name": "backport"}],
                                  "updated_at": "2026-12-02T10:00:00Z"
                                }
                                """)));

        wireMock.stubFor(put(urlEqualTo("/repos/jiekang/jchaos/issues/10/labels"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));

        watcher.tick();

        // Verify Gateway setIssueLabels was called to restore status:discovered
        wireMock.verify(putRequestedFor(urlEqualTo("/repos/jiekang/jchaos/issues/10/labels"))
                .withRequestBody(matchingJsonPath("$.labels", containing("status:discovered"))));

        // Verify label_reverted event was appended
        List<Event> revertedEvents = store.eventsByType(EventTypes.LABEL_REVERTED, 0, 10);
        assertThat(revertedEvents).hasSize(1);
        assertThat(revertedEvents.get(0).bugId()).contains("JDK-1234567");
        assertThat(revertedEvents.get(0).detailJson().orElseThrow()).contains("status:discovered");
    }

    private void insertTamperedIssueFixture() {
        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate(
                    "JDK-1234567",
                    "A cool fix",
                    "0123456789abcdef0123456789abcdef01234567"));
            writer.updateCandidate("JDK-1234567", Optional.empty(), CandidatePatch.create().setIssueNumber(10));
        });
        stubControlIssueNotFound();
        stubIssues("""
                [
                  {
                    "number": 10,
                    "title": "[backport] JDK-1234567: A cool fix",
                    "body": "desc",
                    "state": "open",
                    "labels": [{"name": "backport"}],
                    "updated_at": "2026-12-02T10:00:00Z"
                  }
                ]
                """);
    }

    @Test
    void testIssueCursorNotAdvancedWhenIssueProcessingFails() {
        insertTamperedIssueFixture();
        stubPullsNotModified();
        wireMock.stubFor(put(urlEqualTo("/repos/jiekang/jchaos/issues/10/labels"))
                .willReturn(aResponse().withStatus(500).withBody("{}")));

        watcher.tick();

        // The cycle failed while processing the issue: neither the ETag nor the watermark moved.
        assertThat(store.syncState(SyncKeys.ISSUES_ETAG)).isEmpty();
        assertThat(store.syncState(SyncKeys.ISSUES_WATERMARK)).isEmpty();
        assertThat(store.syncState(SyncKeys.LAST_WATCH_OK)).isEmpty();

        // The next cycle fetches the issue again (no If-None-Match) and repairs the labels.
        wireMock.resetRequests();
        wireMock.stubFor(put(urlEqualTo("/repos/jiekang/jchaos/issues/10/labels"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));
        stubPullsNotModified();
        clock.set(T0.plusSeconds(60));
        watcher.tick();

        wireMock.verify(1, putRequestedFor(urlEqualTo("/repos/jiekang/jchaos/issues/10/labels")));
        wireMock.verify(getRequestedFor(urlPathEqualTo("/repos/jiekang/jchaos/issues"))
                .withQueryParam("labels", equalTo("backport"))
                .withoutHeader("If-None-Match"));
        assertThat(store.syncState(SyncKeys.ISSUES_ETAG)).contains("\"etag_issues\"");
        assertThat(store.syncState(SyncKeys.ISSUES_WATERMARK)).contains(T0.minusSeconds(60).toString());
    }

    @Test
    void testIssueCursorNotAdvancedWhenLaterStepOfCycleFails() {
        stubControlIssueNotFound();
        stubIssues("[]");
        wireMock.stubFor(get(urlPathEqualTo("/repos/jiekang/jchaos/pulls"))
                .withQueryParam("state", equalTo("open"))
                .willReturn(aResponse().withStatus(500).withBody("{}")));

        watcher.tick();

        // Issues were read, but the pulls step failed: the cursor is not committed.
        assertThat(store.syncState(SyncKeys.ISSUES_ETAG)).isEmpty();
        assertThat(store.syncState(SyncKeys.ISSUES_WATERMARK)).isEmpty();
        assertThat(store.syncState(SyncKeys.LAST_WATCH_OK)).isEmpty();

        // A completed cycle commits the cursor together with last_watch_ok.
        stubPullsNotModified();
        watcher.tick();

        assertThat(store.syncState(SyncKeys.ISSUES_ETAG)).contains("\"etag_issues\"");
        assertThat(store.syncState(SyncKeys.ISSUES_WATERMARK)).contains(T0.minusSeconds(120).toString());
        assertThat(store.syncState(SyncKeys.LAST_WATCH_OK)).contains(T0.toString());
    }

    @Test
    void testControlIssuePauseAndResume() {
        stubIssuesNotModified();
        stubPullsNotModified();

        // 1. Initial cycle with paused control issue
        stubControlIssue(123, true);
        watcher.tick();

        // Verify paused state set and paused event recorded
        assertThat(store.syncState(SyncKeys.DISPATCH_PAUSED)).contains("true");
        List<Event> pausedEvents = store.eventsByType(EventTypes.PAUSED, 0, 10);
        assertThat(pausedEvents).hasSize(1);
        assertThat(pausedEvents.get(0).detailJson().orElseThrow()).contains("\"source\":\"label\"");

        // 2. Next cycle with unpaused control issue
        stubControlIssue(123, false);
        watcher.tick();

        // Verify paused state cleared and resumed event recorded
        assertThat(store.syncState(SyncKeys.DISPATCH_PAUSED)).contains("false");
        List<Event> resumedEvents = store.eventsByType(EventTypes.RESUMED, 0, 10);
        assertThat(resumedEvents).hasSize(1);
        assertThat(resumedEvents.get(0).detailJson().orElseThrow()).contains("\"source\":\"label\"");
    }

    @Test
    void testCommandPauseIsKeptAndShownOnTheControlIssue() {
        stubIssuesNotModified();
        stubPullsNotModified();
        stubControlIssue(123, false);
        wireMock.stubFor(put(urlEqualTo("/repos/jiekang/jchaos/issues/123/labels"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));

        // The operator command `pause` sets dispatch_paused, the control issue has no label.
        store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.DISPATCH_PAUSED, "true"));
        watcher.tick();

        assertThat(store.syncState(SyncKeys.DISPATCH_PAUSED)).contains("true");
        assertThat(store.eventsByType(EventTypes.RESUMED, 0, 10)).isEmpty();
        assertThat(store.syncState(SyncKeys.CONTROL_LABEL_PAUSED)).contains("true");
        wireMock.verify(1, putRequestedFor(urlEqualTo("/repos/jiekang/jchaos/issues/123/labels"))
                .withRequestBody(matchingJsonPath("$.labels", containing("jchaos-paused"))));

        // The label is there now: nothing changes, no label event, no further call.
        stubControlIssue(123, true);
        watcher.tick();

        assertThat(store.syncState(SyncKeys.DISPATCH_PAUSED)).contains("true");
        assertThat(store.eventsByType(EventTypes.PAUSED, 0, 10)).isEmpty();
        assertThat(store.eventsByType(EventTypes.RESUMED, 0, 10)).isEmpty();
        wireMock.verify(1, putRequestedFor(urlEqualTo("/repos/jiekang/jchaos/issues/123/labels")));

        // The operator command `resume` removes the label again.
        store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.DISPATCH_PAUSED, "false"));
        watcher.tick();

        assertThat(store.syncState(SyncKeys.DISPATCH_PAUSED)).contains("false");
        assertThat(store.syncState(SyncKeys.CONTROL_LABEL_PAUSED)).contains("false");
        assertThat(store.eventsByType(EventTypes.RESUMED, 0, 10)).isEmpty();
        wireMock.verify(2, putRequestedFor(urlEqualTo("/repos/jiekang/jchaos/issues/123/labels")));
    }

    @Test
    void testNoLabelRevertWhileThePublicationLoopHasAChangeToPublish() {
        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate(
                    "JDK-1234567",
                    "A cool fix",
                    "0123456789abcdef0123456789abcdef01234567"
            ));
            writer.updateCandidate("JDK-1234567", Optional.empty(), jchaos.store.CandidatePatch.create().setIssueNumber(10));
            // the loop published an earlier state of the candidate
            writer.putSyncState(SyncKeys.published("JDK-1234567"), "digest-of-the-earlier-state");
        });

        stubControlIssueNotFound();
        stubPullsNotModified();
        stubIssues("""
                [
                  {
                    "number": 10,
                    "title": "[backport] JDK-1234567: A cool fix",
                    "body": "desc",
                    "state": "open",
                    "labels": [{"name": "backport"}],
                    "updated_at": "2026-12-02T10:00:00Z"
                  }
                ]
                """);

        watcher.tick();

        wireMock.verify(0, putRequestedFor(urlEqualTo("/repos/jiekang/jchaos/issues/10/labels")));
        assertThat(store.eventsByType(EventTypes.LABEL_REVERTED, 0, 10)).isEmpty();
    }

    @Test
    void testCandidateTriageCompletionProcessingAccept() {
        // Seed candidate in discovered status
        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate(
                    "JDK-8212345",
                    "Fix main",
                    "0123456789abcdef0123456789abcdef01234567"
            ));
            writer.updateCandidate("JDK-8212345", Optional.empty(), jchaos.store.CandidatePatch.create().setIssueNumber(12));

            String jobId = "01ABCDEF0123456789ABCDEF01";
            writer.insertJob(new NewJob(
                    jobId,
                    "JDK-8212345",
                    JobKind.TRIAGE,
                    "JDK-82123450123456789abcdef0123456789abcdef01234567"
            ));

            // Transition to SUCCEEDED with outcome ACCEPT and security: true
            String resultJson = """
                    {
                      "schema": "jchaos.result.v1",
                      "kind": "triage",
                      "bug_id": "JDK-8212345",
                      "outcome": "ACCEPT",
                      "security": true,
                      "summary": "Triage verdict is positive"
                    }
                    """;
            writer.transitionJob(jobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            writer.transitionJob(jobId, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson(resultJson));
        });

        stubControlIssueNotFound();
        stubIssuesNotModified();
        stubPullsNotModified();

        watcher.tick();

        // Candidate status should become 'staged' in stage mode
        Optional<Candidate> candidate = store.candidate("JDK-8212345");
        assertThat(candidate).isPresent();
        assertThat(candidate.get().status()).isEqualTo(CandidateStatus.STAGED);
        assertThat(candidate.get().triageVerdict()).contains(TriageVerdict.ACCEPT);
        assertThat(candidate.get().security()).isTrue();

        // Verify events
        List<Event> statusChanges = store.eventsByType(EventTypes.STATUS_CHANGED, 0, 10);
        assertThat(statusChanges).hasSize(1);
        assertThat(statusChanges.get(0).bugId()).contains("JDK-8212345");
        assertThat(statusChanges.get(0).detailJson().orElseThrow())
                .contains("\"from\":\"discovered\"")
                .contains("\"to\":\"staged\"")
                .contains("\"reason\":\"triage_accepted_stage_mode\"");

        List<Event> triageVerdicts = store.eventsByType(EventTypes.TRIAGE_VERDICT, 0, 10);
        assertThat(triageVerdicts).hasSize(1);
        assertThat(triageVerdicts.get(0).bugId()).contains("JDK-8212345");
        assertThat(triageVerdicts.get(0).detailJson().orElseThrow())
                .contains("\"outcome\":\"ACCEPT\"")
                .contains("\"security\":true");
    }

    @Test
    void testCandidateTriageCompletionProcessingExclude() {
        // Seed candidate in discovered status
        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate(
                    "JDK-8212346",
                    "Fix secondary",
                    "abcdefabcdefabcdefabcdefabcdefabcdefabcd"
            ));
            writer.updateCandidate("JDK-8212346", Optional.empty(), jchaos.store.CandidatePatch.create().setIssueNumber(13));

            String jobId = "01ABCDEF0123456789ABCDEF02";
            writer.insertJob(new NewJob(
                    jobId,
                    "JDK-8212346",
                    JobKind.TRIAGE,
                    "JDK-8212346abcdefabcdefabcdefabcdefabcdefabcdefabcd"
            ));

            // Transition to SUCCEEDED with outcome EXCLUDE and security: false
            String resultJson = """
                    {
                      "schema": "jchaos.result.v1",
                      "kind": "triage",
                      "bug_id": "JDK-8212346",
                      "outcome": "EXCLUDE",
                      "security": false,
                      "summary": "Triage verdict is negative"
                    }
                    """;
            writer.transitionJob(jobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            writer.transitionJob(jobId, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setResultJson(resultJson));
        });

        stubControlIssueNotFound();
        stubIssuesNotModified();
        stubPullsNotModified();

        watcher.tick();

        // Candidate status should become 'excluded' in both modes
        Optional<Candidate> candidate = store.candidate("JDK-8212346");
        assertThat(candidate).isPresent();
        assertThat(candidate.get().status()).isEqualTo(CandidateStatus.EXCLUDED);
        assertThat(candidate.get().triageVerdict()).contains(TriageVerdict.EXCLUDE);
        assertThat(candidate.get().security()).isFalse();

        // Verify events
        List<Event> statusChanges = store.eventsByType(EventTypes.STATUS_CHANGED, 0, 10);
        assertThat(statusChanges).hasSize(1);
        assertThat(statusChanges.get(0).bugId()).contains("JDK-8212346");
        assertThat(statusChanges.get(0).detailJson().orElseThrow())
                .contains("\"from\":\"discovered\"")
                .contains("\"to\":\"excluded\"")
                .contains("\"reason\":\"triage_excluded\"");

        List<Event> triageVerdicts = store.eventsByType(EventTypes.TRIAGE_VERDICT, 0, 10);
        assertThat(triageVerdicts).hasSize(1);
        assertThat(triageVerdicts.get(0).bugId()).contains("JDK-8212346");
        assertThat(triageVerdicts.get(0).detailJson().orElseThrow())
                .contains("\"outcome\":\"EXCLUDE\"")
                .contains("\"security\":false");
    }

    @Test
    void testMaxFixAttemptsReachedClosesCandidateAndCancelsActiveJobs() throws Exception {
        JchaosConfig prodConfig = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "production",
                "jchaos.limits.max-fix-attempts", "3"));
        DefaultGitHubGateway prodGateway = new DefaultGitHubGateway(
                prodConfig,
                secrets,
                store,
                clock,
                URI.create(wireMock.baseUrl()),
                java.net.http.HttpClient.newHttpClient(),
                java.time.Duration.ofSeconds(5),
                java.time.Duration.ZERO,
                d -> {});
        CiTracker ciTracker = new CiTracker(store, prodGateway, prodConfig, clock);
        LedgerWatcher prodWatcher = new LedgerWatcher(store, prodGateway, prodConfig, clock, null, ciTracker, null, null, null, null, null, null, null, null);

        String bugId = "JDK-8212347";
        String headSha = "1111111111111111111111111111111111111111";
        String branch = "backport/JDK-8212347-fix";
        int prNum = 101;

        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate(bugId, "A cool fix", "1111111111111111111111111111111111111111"));
            writer.updateCandidate(bugId, Optional.empty(), CandidatePatch.create()
                    .setStatus(CandidateStatus.FIXING)
                    .setBranch(branch)
                    .setPrNumber(prNum)
                    .setIssueNumber(11));

            // Insert 3 fix jobs to reach maxFixAttempts (3)
            for (int i = 1; i <= 3; i++) {
                String jid = "job-fix-" + i;
                writer.insertJob(new NewJob(jid, bugId, JobKind.FIX, "fp-" + i, i));
                if (i < 3) {
                    writer.transitionJob(jid, JobState.QUEUED, JobPatch.to(JobState.FAILED).setFailureReason("failed"));
                }
            }
            // Job 3 is still QUEUED

            // Upsert a failed CI run for headSha
            writer.upsertCiRun(new CiRun(
                    prNum,
                    headSha,
                    OptionalLong.of(999L),
                    Optional.empty(),
                    Optional.of("completed"),
                    Optional.of("failure"),
                    Optional.of("[]"),
                    T0));
        });

        stubControlIssueNotFound();
        stubIssuesNotModified();
        stubPullsNotModified();

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/git/ref/heads/" + branch))
                .willReturn(aResponse().withStatus(200).withBody("{\"object\":{\"sha\":\"" + headSha + "\"}}")));
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/actions/runs?head_sha=" + headSha + "&event=push"))
                .willReturn(aResponse().withStatus(200).withBody("{\"workflow_runs\":[]}")));
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/pulls/" + prNum))
                .willReturn(aResponse().withStatus(200).withBody(String.format("""
                        {
                          "number": %d,
                          "title": "Fix title",
                          "body": "Fix body",
                          "state": "open",
                          "head": { "ref": "%s", "sha": "%s" },
                          "base": { "ref": "master" },
                          "labels": [],
                          "updated_at": "2026-12-02T12:00:00Z"
                        }
                        """, prNum, branch, headSha))));
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues/" + prNum + "/comments?per_page=100"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));
        wireMock.stubFor(post(urlEqualTo("/repos/jiekang/jchaos/issues/" + prNum + "/comments"))
                .willReturn(aResponse().withStatus(201).withBody("{\"id\":1}")));
        wireMock.stubFor(patch(urlEqualTo("/repos/jiekang/jchaos/pulls/" + prNum))
                .willReturn(aResponse().withStatus(200).withBody("{\"number\":" + prNum + ",\"state\":\"closed\"}")));
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues/11"))
                .willReturn(aResponse().withStatus(200).withBody("{\"number\":11,\"state\":\"open\",\"title\":\"title\",\"labels\":[]}")));
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues/11/comments?per_page=100"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));
        wireMock.stubFor(post(urlEqualTo("/repos/jiekang/jchaos/issues/11/comments"))
                .willReturn(aResponse().withStatus(201).withBody("{\"id\":2}")));
        wireMock.stubFor(patch(urlEqualTo("/repos/jiekang/jchaos/issues/11"))
                .willReturn(aResponse().withStatus(200).withBody("{\"number\":11,\"state\":\"closed\"}")));
        wireMock.stubFor(put(urlEqualTo("/repos/jiekang/jchaos/issues/11/labels"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));

        prodWatcher.tick();

        Candidate candidate = store.candidate(bugId).orElseThrow();
        assertThat(candidate.status()).isEqualTo(CandidateStatus.CLOSED);
        assertThat(candidate.failureReason().orElse("")).contains("max_fix_attempts_reached");

        Job cancelledJob = store.job("job-fix-3").orElseThrow();
        assertThat(cancelledJob.state()).isEqualTo(JobState.CANCELLED);
        assertThat(cancelledJob.failureReason().orElse("")).contains("max_fix_attempts_reached");

        List<Event> cancelEvents = store.eventsByType(EventTypes.JOB_CANCELLED, 0, 10);
        assertThat(cancelEvents).anyMatch(e -> e.jobId().filter("job-fix-3"::equals).isPresent());

        List<Event> prClosed = store.eventsByType(EventTypes.PR_CLOSED, 0, 10);
        assertThat(prClosed).hasSize(1);
        assertThat(prClosed.get(0).bugId()).contains(bugId);
        assertThat(prClosed.get(0).detailJson().orElseThrow())
                .contains("\"pr\":" + prNum)
                .contains("\"reason\":\"max_fix_attempts_reached\"");
    }

    @Test
    void testT14CiTimeoutMeasuresElapsedTimeFromBranchPushedNotCandidateUpdatedAt() {
        JchaosConfig prodConfig = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "production",
                "jchaos.ci.start-timeout", "30m",
                "jchaos.limits.max-ci-retriggers", "2"));

        RecordingGitHubGateway recordGateway = new RecordingGitHubGateway();
        CiTracker ciTracker = new CiTracker(store, recordGateway, prodConfig, clock);

        String retriggerSha = "3333333333333333333333333333333333333333";
        MirrorManager testMirror = new GitMirrorManager(
                home,
                "master",
                new GitMirrorManager.Remote("https://github.com/jiekang/jchaos.git", jchaos.git.GitCommand.Protocol.HTTPS),
                new GitMirrorManager.Remote("https://github.com/openjdk/jdk.git", jchaos.git.GitCommand.Protocol.HTTPS),
                Optional::empty,
                new jchaos.git.DefaultProcessRunner(clock),
                new jchaos.git.MirrorLock(),
                clock) {
            @Override
            public String createEmptyCommit(String parentSha, String message) {
                return retriggerSha;
            }
        };

        LedgerWatcher prodWatcher = new LedgerWatcher(
                store, recordGateway, prodConfig, clock,
                null, ciTracker, null, null, null, testMirror, null, null, null, null);

        String bugId = "JDK-8212350";
        String headSha = "1111111111111111111111111111111111111111";
        String branch = "backport/JDK-8212350-fix";
        recordGateway.pushBranch(jchaos.github.OpContext.bug(bugId), branch, headSha, false);
        int prNum = recordGateway.ensurePull(jchaos.github.OpContext.bug(bugId), new jchaos.github.Markers.BackportMarker(bugId, headSha), branch, "Title", "Body").value().number();

        // At T0: Candidate is created and branch_pushed event is recorded
        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate(bugId, "Fix 1", headSha));
            writer.updateCandidate(bugId, Optional.empty(), CandidatePatch.create()
                    .setStatus(CandidateStatus.PR_OPEN)
                    .setBranch(branch)
                    .setPrNumber(prNum));
            writer.appendEvent(NewEvent.of(EventTypes.BRANCH_PUSHED)
                    .bug(bugId)
                    .with("branch", branch)
                    .with("pr", prNum)
                    .with("head_sha", headSha));
        });

        // At T0 + 10m: Unrelated write happens, resetting candidate.updatedAt() to T0 + 10m
        clock.set(T0.plusSeconds(600));
        store.run(Durability.NORMAL, writer -> {
            writer.updateCandidate(bugId, Optional.empty(), CandidatePatch.create().setSecurity(true));
        });

        // At T0 + 35m: Elapsed time from push is 35m (> 30m startTimeout).
        // If updatedAt was used, elapsed time would only be 25m (< 30m) and T14 would not fire.
        clock.set(T0.plusSeconds(2100));

        prodWatcher.tick();

        Candidate candidate = store.candidate(bugId).orElseThrow();
        assertThat(candidate.ciRetriggers()).isEqualTo(1);

        List<Event> retriggers = store.eventsByType(EventTypes.CI_RETRIGGER, 0, 10);
        assertThat(retriggers).hasSize(1);
        assertThat(retriggers.get(0).bugId()).contains(bugId);
        assertThat(retriggers.get(0).detailJson().orElseThrow())
                .contains("\"head_sha\":\"" + retriggerSha + "\"")
                .contains("\"count\":1")
                .contains("\"cause\":\"ci_unavailable\"");
    }

    @Test
    void testT14CancelledRunHasItsFailedJobsRerunWithoutACommitAndTheTimeoutRestarts() {
        JchaosConfig prodConfig = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "production",
                "jchaos.ci.timeout", "60m",
                "jchaos.limits.max-ci-retriggers", "2"));

        RecordingGitHubGateway recordGateway = new RecordingGitHubGateway();
        CiTracker ciTracker = new CiTracker(store, recordGateway, prodConfig, clock);

        MirrorManager testMirror = new GitMirrorManager(
                home,
                "master",
                new GitMirrorManager.Remote("https://github.com/jiekang/jchaos.git", jchaos.git.GitCommand.Protocol.HTTPS),
                new GitMirrorManager.Remote("https://github.com/openjdk/jdk.git", jchaos.git.GitCommand.Protocol.HTTPS),
                Optional::empty,
                new jchaos.git.DefaultProcessRunner(clock),
                new jchaos.git.MirrorLock(),
                clock) {
            @Override
            public String createEmptyCommit(String parentSha, String message) {
                throw new AssertionError("a completed run is re-run, no empty commit is made");
            }
        };

        LedgerWatcher prodWatcher = new LedgerWatcher(
                store, recordGateway, prodConfig, clock,
                null, ciTracker, null, null, null, testMirror, null, null, null, null);

        String bugId = "JDK-8212352";
        String headSha = "1111111111111111111111111111111111111111";
        String branch = "backport/JDK-8212352-fix";
        recordGateway.pushBranch(jchaos.github.OpContext.bug(bugId), branch, headSha, false);
        int prNum = recordGateway.ensurePull(jchaos.github.OpContext.bug(bugId), new jchaos.github.Markers.BackportMarker(bugId, headSha), branch, "Title", "Body").value().number();

        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate(bugId, "Fix 3", headSha));
            writer.updateCandidate(bugId, Optional.empty(), CandidatePatch.create()
                    .setStatus(CandidateStatus.PR_OPEN)
                    .setBranch(branch)
                    .setPrNumber(prNum));
            writer.appendEvent(NewEvent.of(EventTypes.BRANCH_PUSHED)
                    .bug(bugId)
                    .with("branch", branch)
                    .with("pr", prNum)
                    .with("head_sha", headSha));
            writer.upsertCiRun(new CiRun(prNum, headSha, OptionalLong.of(7001L), Optional.empty(),
                    Optional.of("completed"), Optional.of("cancelled"), Optional.of("[\"test-linux-x64\"]"), T0));
        });

        // Two hours after the push the run is cancelled: its failed jobs run again, on the same head
        clock.set(T0.plusSeconds(7200));
        prodWatcher.tick();

        assertThat(recordGateway.rerunRuns).containsExactly(7001L);
        assertThat(recordGateway.remoteBranchesMap.get(branch)).isEqualTo(headSha);
        assertThat(store.candidate(bugId).orElseThrow().ciRetriggers()).isEqualTo(1);
        CiRun recorded = store.ciRun(prNum, headSha).orElseThrow();
        assertThat(recorded.status()).contains("queued");
        assertThat(recorded.conclusion()).isEmpty();
        assertThat(recorded.failedJobsJson()).isEmpty();
        assertThat(store.eventsByType(EventTypes.CI_RETRIGGER, 0, 10))
                .singleElement()
                .satisfies(e -> assertThat(e.detailJson().orElseThrow())
                        .contains("\"head_sha\":\"" + headSha + "\"", "\"count\":1", "\"cause\":\"ci_unavailable\"",
                                "\"method\":\"rerun_failed_jobs\""));

        // The re-run has not completed after ten minutes: ci.timeout counts from the re-run, not from the push
        clock.set(T0.plusSeconds(7800));
        prodWatcher.tick();

        assertThat(recordGateway.rerunRuns).containsExactly(7001L);
        assertThat(store.candidate(bugId).orElseThrow().ciRetriggers()).isEqualTo(1);
    }

    @Test
    void testT14FallsBackToTheEmptyCommitWhenGitHubCannotRerunTheRun() {
        JchaosConfig prodConfig = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "production",
                "jchaos.limits.max-ci-retriggers", "2"));

        RecordingGitHubGateway recordGateway = new RecordingGitHubGateway();
        recordGateway.rerunResult = jchaos.github.RerunResult.NOT_RERUNNABLE;
        CiTracker ciTracker = new CiTracker(store, recordGateway, prodConfig, clock);

        String retriggerSha = "3333333333333333333333333333333333333333";
        MirrorManager testMirror = new GitMirrorManager(
                home,
                "master",
                new GitMirrorManager.Remote("https://github.com/jiekang/jchaos.git", jchaos.git.GitCommand.Protocol.HTTPS),
                new GitMirrorManager.Remote("https://github.com/openjdk/jdk.git", jchaos.git.GitCommand.Protocol.HTTPS),
                Optional::empty,
                new jchaos.git.DefaultProcessRunner(clock),
                new jchaos.git.MirrorLock(),
                clock) {
            @Override
            public String createEmptyCommit(String parentSha, String message) {
                return retriggerSha;
            }
        };

        LedgerWatcher prodWatcher = new LedgerWatcher(
                store, recordGateway, prodConfig, clock,
                null, ciTracker, null, null, null, testMirror, null, null, null, null);

        String bugId = "JDK-8212353";
        String headSha = "1111111111111111111111111111111111111111";
        String branch = "backport/JDK-8212353-fix";
        recordGateway.pushBranch(jchaos.github.OpContext.bug(bugId), branch, headSha, false);
        int prNum = recordGateway.ensurePull(jchaos.github.OpContext.bug(bugId), new jchaos.github.Markers.BackportMarker(bugId, headSha), branch, "Title", "Body").value().number();

        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate(bugId, "Fix 4", headSha));
            writer.updateCandidate(bugId, Optional.empty(), CandidatePatch.create()
                    .setStatus(CandidateStatus.PR_OPEN)
                    .setBranch(branch)
                    .setPrNumber(prNum));
            writer.appendEvent(NewEvent.of(EventTypes.BRANCH_PUSHED)
                    .bug(bugId)
                    .with("branch", branch)
                    .with("pr", prNum)
                    .with("head_sha", headSha));
            writer.upsertCiRun(new CiRun(prNum, headSha, OptionalLong.of(7002L), Optional.empty(),
                    Optional.of("completed"), Optional.of("timed_out"), Optional.empty(), T0));
        });

        clock.set(T0.plusSeconds(600));
        prodWatcher.tick();

        assertThat(recordGateway.rerunRuns).containsExactly(7002L);
        assertThat(store.candidate(bugId).orElseThrow().ciRetriggers()).isEqualTo(1);
        assertThat(store.eventsByType(EventTypes.CI_RETRIGGER, 0, 10))
                .singleElement()
                .satisfies(e -> assertThat(e.detailJson().orElseThrow())
                        .contains("\"head_sha\":\"" + retriggerSha + "\"")
                        .doesNotContain("rerun_failed_jobs"));
    }

    @Test
    void testT14TimesStartOfCiFromMasterSyncThatCreatedTheHead() {
        JchaosConfig prodConfig = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "production",
                "jchaos.ci.start-timeout", "30m",
                "jchaos.limits.max-ci-retriggers", "0"));

        RecordingGitHubGateway recordGateway = new RecordingGitHubGateway();
        CiTracker ciTracker = new CiTracker(store, recordGateway, prodConfig, clock);

        LedgerWatcher prodWatcher = new LedgerWatcher(
                store, recordGateway, prodConfig, clock,
                null, ciTracker, null, null, null, null, null, null, null, null);

        String bugId = "JDK-8212354";
        String pushedSha = "1111111111111111111111111111111111111111";
        String syncedSha = "5555555555555555555555555555555555555555";
        String branch = "backport/JDK-8212354-fix";
        recordGateway.pushBranch(jchaos.github.OpContext.bug(bugId), branch, pushedSha, false);
        int prNum = recordGateway.ensurePull(jchaos.github.OpContext.bug(bugId), new jchaos.github.Markers.BackportMarker(bugId, pushedSha), branch, "Title", "Body").value().number();

        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate(bugId, "Fix 5", pushedSha));
            writer.updateCandidate(bugId, Optional.empty(), CandidatePatch.create()
                    .setStatus(CandidateStatus.PR_OPEN)
                    .setBranch(branch)
                    .setPrNumber(prNum));
            writer.appendEvent(NewEvent.of(EventTypes.BRANCH_PUSHED)
                    .bug(bugId)
                    .with("branch", branch)
                    .with("pr", prNum)
                    .with("head_sha", pushedSha));
        });

        // Two hours later the branch is synced with master: the event records the replaced head, GitHub has a new one
        clock.set(T0.plusSeconds(7200));
        store.run(Durability.NORMAL, writer -> writer.appendEvent(NewEvent.of(EventTypes.BRANCH_UPDATED)
                .bug(bugId)
                .with("pr", prNum)
                .with("head_sha", pushedSha)
                .with("reason", "master_sync")));
        recordGateway.remoteBranchesMap.put(branch, syncedSha);

        // One minute after the sync the new head has no CI run yet: well inside start-timeout, so nothing fails
        clock.set(T0.plusSeconds(7260));
        prodWatcher.tick();

        assertThat(store.candidate(bugId).orElseThrow().status()).isEqualTo(CandidateStatus.PR_OPEN);
        assertThat(recordGateway.closedPulls).isEmpty();
    }

    @Test
    void testT14RecordedIntentGuardReusesRecordedPushCommit() {
        JchaosConfig prodConfig = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "production",
                "jchaos.ci.start-timeout", "30m",
                "jchaos.limits.max-ci-retriggers", "2"));

        RecordingGitHubGateway recordGateway = new RecordingGitHubGateway();
        CiTracker ciTracker = new CiTracker(store, recordGateway, prodConfig, clock);

        String recordedSha = "4444444444444444444444444444444444444444";
        MirrorManager testMirror = new GitMirrorManager(
                home,
                "master",
                new GitMirrorManager.Remote("https://github.com/jiekang/jchaos.git", jchaos.git.GitCommand.Protocol.HTTPS),
                new GitMirrorManager.Remote("https://github.com/openjdk/jdk.git", jchaos.git.GitCommand.Protocol.HTTPS),
                Optional::empty,
                new jchaos.git.DefaultProcessRunner(clock),
                new jchaos.git.MirrorLock(),
                clock) {
            @Override
            public String createEmptyCommit(String parentSha, String message) {
                throw new AssertionError("createEmptyCommit should not be called when recorded intent exists");
            }
        };

        LedgerWatcher prodWatcher = new LedgerWatcher(
                store, recordGateway, prodConfig, clock,
                null, ciTracker, null, null, null, testMirror, null, null, null, null);

        String bugId = "JDK-8212351";
        String headSha = "1111111111111111111111111111111111111111";
        String branch = "backport/JDK-8212351-fix";
        recordGateway.pushBranch(jchaos.github.OpContext.bug(bugId), branch, headSha, false);
        int prNum = recordGateway.ensurePull(jchaos.github.OpContext.bug(bugId), new jchaos.github.Markers.BackportMarker(bugId, headSha), branch, "Title", "Body").value().number();

        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate(bugId, "Fix 2", headSha));
            writer.updateCandidate(bugId, Optional.empty(), CandidatePatch.create()
                    .setStatus(CandidateStatus.PR_OPEN)
                    .setBranch(branch)
                    .setPrNumber(prNum));
            writer.appendEvent(NewEvent.of(EventTypes.BRANCH_PUSHED)
                    .bug(bugId)
                    .with("branch", branch)
                    .with("pr", prNum)
                    .with("head_sha", headSha));
        });

        // Record an open push_branch intent for this candidate and branch
        Intent.begin(store, "push_branch", branch + ":" + recordedSha, Optional.of(bugId), Optional.empty());

        // Advance clock past start-timeout
        clock.set(T0.plusSeconds(2100));

        prodWatcher.tick();

        Candidate candidate = store.candidate(bugId).orElseThrow();
        assertThat(candidate.ciRetriggers()).isEqualTo(1);

        List<Event> retriggers = store.eventsByType(EventTypes.CI_RETRIGGER, 0, 10);
        assertThat(retriggers).hasSize(1);
        assertThat(retriggers.get(0).bugId()).contains(bugId);
        assertThat(retriggers.get(0).detailJson().orElseThrow())
                .contains("\"head_sha\":\"" + recordedSha + "\"");
    }

    @Test
    void testT14DoesNotRetriggerWhenPausedOrPrClosed() {
        JchaosConfig prodConfig = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "production",
                "jchaos.ci.start-timeout", "30m",
                "jchaos.limits.max-ci-retriggers", "2"));

        RecordingGitHubGateway recordGateway = new RecordingGitHubGateway();
        CiTracker ciTracker = new CiTracker(store, recordGateway, prodConfig, clock);

        MirrorManager testMirror = new GitMirrorManager(
                home,
                "master",
                new GitMirrorManager.Remote("https://github.com/jiekang/jchaos.git", jchaos.git.GitCommand.Protocol.HTTPS),
                new GitMirrorManager.Remote("https://github.com/openjdk/jdk.git", jchaos.git.GitCommand.Protocol.HTTPS),
                Optional::empty,
                new jchaos.git.DefaultProcessRunner(clock),
                new jchaos.git.MirrorLock(),
                clock) {
            @Override
            public String createEmptyCommit(String parentSha, String message) {
                return "3333333333333333333333333333333333333333";
            }
        };

        LedgerWatcher prodWatcher = new LedgerWatcher(
                store, recordGateway, prodConfig, clock,
                null, ciTracker, null, null, null, testMirror, null, null, null, null);

        String bugId = "JDK-8212352";
        String headSha = "1111111111111111111111111111111111111111";
        String branch = "backport/JDK-8212352-fix";
        recordGateway.pushBranch(jchaos.github.OpContext.bug(bugId), branch, headSha, false);
        int prNum = recordGateway.ensurePull(jchaos.github.OpContext.bug(bugId), new jchaos.github.Markers.BackportMarker(bugId, headSha), branch, "Title", "Body").value().number();

        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate(bugId, "Fix 3", headSha));
            writer.updateCandidate(bugId, Optional.empty(), CandidatePatch.create()
                    .setStatus(CandidateStatus.PR_OPEN)
                    .setBranch(branch)
                    .setPrNumber(prNum));
            writer.appendEvent(NewEvent.of(EventTypes.BRANCH_PUSHED)
                    .bug(bugId)
                    .with("branch", branch)
                    .with("pr", prNum)
                    .with("head_sha", headSha));
        });

        // Advance clock past timeout
        clock.set(T0.plusSeconds(2100));

        // 1. When dispatch is paused:
        store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.DISPATCH_PAUSED, "true"));
        prodWatcher.tick();
        assertThat(store.candidate(bugId).orElseThrow().ciRetriggers()).isZero();

        // 2. Resume dispatch, but close the PR on GitHub:
        store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.DISPATCH_PAUSED, "false"));
        recordGateway.closePull(jchaos.github.OpContext.bug(bugId), prNum, "Closed by human");
        prodWatcher.tick();
        assertThat(store.candidate(bugId).orElseThrow().ciRetriggers()).isZero();
    }

    @Test
    void testProcessPullsReconcilesDaemonReview() {
        JchaosConfig prodConfig = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "production"));

        RecordingGitHubGateway recordGateway = new RecordingGitHubGateway();
        CiTracker ciTracker = new CiTracker(store, recordGateway, prodConfig, clock);
        jchaos.pr.ResultProcessor resultProcessor = new jchaos.pr.ResultProcessor(store, recordGateway, null, null, null, prodConfig, clock);

        LedgerWatcher prodWatcher = new LedgerWatcher(
                store, recordGateway, prodConfig, clock,
                null, ciTracker, resultProcessor, null, null, null, null, null, null, null);

        String bugId = "JDK-8212353";
        String headSha = "1111111111111111111111111111111111111111";
        String branch = "backport/JDK-8212353-fix";
        String jobId = "01JREVIEW00000000000000001";

        recordGateway.pushBranch(jchaos.github.OpContext.bug(bugId), branch, headSha, false);
        int prNum = recordGateway.ensurePull(jchaos.github.OpContext.bug(bugId), new jchaos.github.Markers.BackportMarker(bugId, headSha), branch, "Title", "Body").value().number();

        // Seed a succeeded REVIEW job
        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate(bugId, "Fix 4", headSha));
            writer.updateCandidate(bugId, Optional.empty(), CandidatePatch.create()
                    .setStatus(CandidateStatus.REVIEWING)
                    .setBranch(branch)
                    .setPrNumber(prNum));
            writer.insertJob(new NewJob(jobId, bugId, JobKind.REVIEW, bugId + headSha));
            writer.transitionJob(jobId, JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            writer.transitionJob(jobId, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED)
                    .setResultJson("{\"schema\":\"jchaos.result.v1\",\"kind\":\"review\",\"bug_id\":\"" + bugId + "\",\"outcome\":\"APPROVE\",\"summary\":\"looks good\",\"head_sha\":\"" + headSha + "\"}"));
        });

        // Seed a review on GitHub from daemon's login
        recordGateway.seedReview(prNum, new ReviewSnapshot(101L, recordGateway.authenticatedLogin(), headSha, "looks good"));

        prodWatcher.tick();

        // Verify review_posted event was recorded
        List<Event> events = store.eventsByType(EventTypes.REVIEW_POSTED, 0, 10);
        assertThat(events).hasSize(1);
        assertThat(events.get(0).bugId()).contains(bugId);
        assertThat(events.get(0).jobId()).contains(jobId);
    }

    @Test
    void testPollCiSkipsCompletedCiRun() {
        JchaosConfig prodConfig = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "production"));

        RecordingGitHubGateway recordGateway = new RecordingGitHubGateway();
        CiTracker ciTracker = new CiTracker(store, recordGateway, prodConfig, clock);

        LedgerWatcher prodWatcher = new LedgerWatcher(
                store, recordGateway, prodConfig, clock,
                null, ciTracker, null, null, null, null, null, null, null, null);

        String bugId = "JDK-8212354";
        String headSha = "1111111111111111111111111111111111111111";
        String branch = "backport/JDK-8212354-fix";

        recordGateway.pushBranch(jchaos.github.OpContext.bug(bugId), branch, headSha, false);
        int prNum = recordGateway.ensurePull(jchaos.github.OpContext.bug(bugId), new jchaos.github.Markers.BackportMarker(bugId, headSha), branch, "Title", "Body").value().number();

        // Seed a completed CI run in store
        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate(bugId, "Fix 5", headSha));
            writer.updateCandidate(bugId, Optional.empty(), CandidatePatch.create()
                    .setStatus(CandidateStatus.PR_OPEN)
                    .setBranch(branch)
                    .setPrNumber(prNum));
            writer.upsertCiRun(new CiRun(prNum, headSha, OptionalLong.of(999L), Optional.of("2222222222222222222222222222222222222222"),
                    Optional.of("completed"), Optional.of("success"), Optional.empty(), T0));
        });

        prodWatcher.tick();

        // No CI_RUN_OBSERVED event should be added because polling was skipped
        assertThat(store.eventsByType(EventTypes.CI_RUN_OBSERVED, 0, 10)).isEmpty();
    }

    @Test
    void testFanOutUsesSnapshotsAndIssueCache() {
        JchaosConfig prodConfig = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "production"));

        String bugId = "JDK-8212353";
        String headSha = "2222222222222222222222222222222222222222";
        String branch = "backport/JDK-8212353-fix";
        int prNum = 150;
        int issueNum = 50;

        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate(bugId, "Fanout bug", headSha));
            writer.updateCandidate(bugId, Optional.empty(), CandidatePatch.create()
                    .setStatus(CandidateStatus.PR_OPEN)
                    .setBranch(branch)
                    .setPrNumber(prNum)
                    .setIssueNumber(issueNum));
            writer.upsertCiRun(new CiRun(
                    prNum,
                    headSha,
                    OptionalLong.of(888L),
                    Optional.empty(),
                    Optional.of("completed"),
                    Optional.of("success"),
                    Optional.of("[]"),
                    T0));
        });

        stubControlIssueNotFound();

        // Stub backport issues returning issue #50
        wireMock.stubFor(get(urlPathEqualTo("/repos/jiekang/jchaos/issues"))
                .withQueryParam("labels", equalTo("backport"))
                .withQueryParam("state", equalTo("all"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("ETag", "W/\"issues1\"")
                        .withBody(String.format("""
                                [
                                  {
                                    "number": %d,
                                    "title": "[backport] %s: Fanout bug",
                                    "body": "body",
                                    "state": "open",
                                    "labels": [{"name": "backport"}, {"name": "status:pr-open"}],
                                    "updated_at": "2026-12-02T12:00:00Z"
                                  }
                                ]
                                """, issueNum, bugId))));

        // Stub open backport pulls returning PR #150 with system labels
        wireMock.stubFor(get(urlPathEqualTo("/repos/jiekang/jchaos/pulls"))
                .withQueryParam("state", equalTo("open"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("ETag", "W/\"pulls1\"")
                        .withBody(String.format("""
                                [
                                  {
                                    "number": %d,
                                    "title": "Fix title",
                                    "body": "Fix body",
                                    "state": "open",
                                    "head": { "ref": "%s", "sha": "%s" },
                                    "base": { "ref": "master" },
                                    "labels": [{"name": "jchaos:pr-open"}],
                                    "updated_at": "2026-12-02T12:00:00Z"
                                  }
                                ]
                                """, prNum, branch, headSha))));

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/pulls/" + prNum + "/reviews?per_page=100"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));

        // Stub remoteBranches with matching-refs prefix "backport/"
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/git/matching-refs/heads/backport/"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody(String.format("""
                                [
                                  {
                                    "ref": "refs/heads/%s",
                                    "object": {"sha": "%s"}
                                  }
                                ]
                                """, branch, headSha))));

        LedgerWatcher prodWatcher = new LedgerWatcher(
                store, gateway, prodConfig, clock,
                null, null, null, null, null, null, null, null, null, null);

        prodWatcher.tick();

        // Verify that matching-refs and batch pulls were called
        wireMock.verify(getRequestedFor(urlEqualTo("/repos/jiekang/jchaos/git/matching-refs/heads/backport/")));
        wireMock.verify(getRequestedFor(urlPathEqualTo("/repos/jiekang/jchaos/pulls")));

        // Verify that redundant individual single-item GET calls for PR, branch, and issue were NOT made
        wireMock.verify(0, getRequestedFor(urlEqualTo("/repos/jiekang/jchaos/git/ref/heads/" + branch)));
        wireMock.verify(0, getRequestedFor(urlEqualTo("/repos/jiekang/jchaos/pulls/" + prNum)));
        wireMock.verify(0, getRequestedFor(urlEqualTo("/repos/jiekang/jchaos/issues/" + issueNum)));
    }
}
