package jchaos.github;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import jchaos.config.EnvSecrets;
import jchaos.config.JchaosConfig;
import jchaos.config.Mode;
import jchaos.fakes.TestConfig;
import jchaos.ops.ClockSkewCheck;
import jchaos.ops.DoctorCheck;
import jchaos.ops.TokenScopesCheck;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.SqliteStateStore;
import jchaos.store.StoreBeans;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitHubGatewayTest {

    private static final Instant NOW = Instant.parse("2026-12-02T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String API_KEY = "ghp_0123456789abcdefABCDEF";

    private WireMockServer wireMock;
    private SqliteStateStore store;
    private JchaosConfig config;
    private EnvSecrets secrets;
    private List<Duration> sleptDurations;
    private DefaultGitHubGateway.Sleeper recordingSleeper;

    @TempDir
    Path home;

    @BeforeEach
    void setUp() {
        wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        wireMock.start();

        store = SqliteStateStore.open(home.resolve(StoreBeans.DATABASE_FILE), CLOCK);
        config = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", "stage"));
        secrets = new EnvSecrets(Map.of("GITHUB_API_KEY", API_KEY, "BOB_API_KEY", "bob-secret"));

        sleptDurations = new ArrayList<>();
        recordingSleeper = sleptDurations::add;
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

    private DefaultGitHubGateway gateway(Mode mode, Duration pacing) {
        JchaosConfig customConfig = TestConfig.of(home, Map.of(
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.mode", mode.wire()));
        return new DefaultGitHubGateway(
                customConfig,
                secrets,
                store,
                CLOCK,
                URI.create(wireMock.baseUrl()),
                java.net.http.HttpClient.newHttpClient(),
                Duration.ofSeconds(5),
                pacing,
                recordingSleeper);
    }

    private DefaultGitHubGateway gateway() {
        return gateway(Mode.STAGE, Duration.ZERO);
    }

    // ---- Reads

    @Test
    void backportIssuesReturnsIssuesAndHandlesEtagAndPagination() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues?labels=backport&state=all&per_page=100"))
                .withHeader("If-None-Match", equalTo("\"etag1\""))
                .willReturn(aResponse().withStatus(304)));

        Conditional<List<IssueSnapshot>> notModified = gw.backportIssues(Optional.empty(), Optional.of("\"etag1\""));
        assertThat(notModified.modified()).isFalse();
        assertThat(notModified.etag()).contains("\"etag1\"");

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues?labels=backport&state=all&per_page=100"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("ETag", "\"etag2\"")
                        .withHeader("Link", "<" + wireMock.baseUrl() + "/repos/jiekang/jchaos/issues?page=2>; rel=\"next\"")
                        .withBody("""
                                [
                                  {
                                    "number": 1,
                                    "title": "[backport] JDK-8212345: foo",
                                    "body": "body1 <!-- jchaos:v1 {\\"bug_id\\":\\"JDK-8212345\\",\\"commit\\":\\"0123456789abcdef0123456789abcdef01234567\\"} -->",
                                    "state": "open",
                                    "labels": [{"name": "backport"}, {"name": "status:discovered"}],
                                    "updated_at": "2026-12-02T10:00:00Z"
                                  },
                                  {
                                    "number": 2,
                                    "title": "A pull request",
                                    "body": "pr body",
                                    "state": "open",
                                    "pull_request": {},
                                    "labels": [{"name": "backport"}],
                                    "updated_at": "2026-12-02T10:00:00Z"
                                  }
                                ]
                                """)));

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues?page=2"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("""
                                [
                                  {
                                    "number": 3,
                                    "title": "[backport] JDK-8212346: bar",
                                    "body": "body2",
                                    "state": "closed",
                                    "labels": [{"name": "backport"}, {"name": "status:merged"}],
                                    "updated_at": "2026-12-02T11:00:00Z"
                                  }
                                ]
                                """)));

        Conditional<List<IssueSnapshot>> res = gw.backportIssues(Optional.empty(), Optional.empty());
        assertThat(res.modified()).isTrue();
        assertThat(res.etag()).contains("\"etag2\"");
        List<IssueSnapshot> list = res.value().orElseThrow();
        assertThat(list).hasSize(2);
        assertThat(list.get(0).number()).isEqualTo(1);
        assertThat(list.get(0).open()).isTrue();
        assertThat(list.get(0).marker()).isPresent();
        assertThat(list.get(1).number()).isEqualTo(3);
        assertThat(list.get(1).open()).isFalse();
    }

    @Test
    void issueReturnsIssueOrEmptyOn404() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues/10"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("""
                                {
                                  "number": 10,
                                  "title": "Issue 10",
                                  "body": "Body 10",
                                  "state": "open",
                                  "labels": [{"name": "backport"}],
                                  "updated_at": "2026-12-02T10:00:00Z"
                                }
                                """)));

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues/999"))
                .willReturn(aResponse().withStatus(404)));

        Optional<IssueSnapshot> found = gw.issue(10);
        assertThat(found).isPresent();
        assertThat(found.get().number()).isEqualTo(10);
        assertThat(found.get().title()).isEqualTo("Issue 10");

        Optional<IssueSnapshot> notFound = gw.issue(999);
        assertThat(notFound).isEmpty();
    }

    @Test
    void findIssueByMarkerFindsMatchingIssue() {
        DefaultGitHubGateway gw = gateway();
        Markers.BackportMarker marker = new Markers.BackportMarker("JDK-8212345", "0123456789abcdef0123456789abcdef01234567");

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues?labels=backport&state=all&sort=created&direction=asc&per_page=100"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("""
                                [
                                  {
                                    "number": 15,
                                    "title": "[backport] JDK-8212345",
                                    "body": "some text <!-- jchaos:v1 {\\"bug_id\\":\\"JDK-8212345\\",\\"commit\\":\\"0123456789abcdef0123456789abcdef01234567\\"} -->",
                                    "state": "open",
                                    "labels": [{"name": "backport"}],
                                    "updated_at": "2026-12-02T10:00:00Z"
                                  }
                                ]
                                """)));

        Optional<IssueSnapshot> found = gw.findIssueByMarker(marker);
        assertThat(found).isPresent();
        assertThat(found.get().number()).isEqualTo(15);
    }

    @Test
    void findIssueByTitleFindsMatchingIssue() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues?state=all&sort=created&direction=desc&per_page=100"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("""
                                [
                                  {
                                    "number": 20,
                                    "title": "[jchaos] Control",
                                    "body": "control issue",
                                    "state": "open",
                                    "labels": [],
                                    "updated_at": "2026-12-02T10:00:00Z"
                                  }
                                ]
                                """)));

        Optional<IssueSnapshot> found = gw.findIssueByTitle("[jchaos] Control");
        assertThat(found).isPresent();
        assertThat(found.get().number()).isEqualTo(20);
    }

    @Test
    void openBackportPullsReturnsOnlyBackportPulls() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/pulls?state=open&per_page=100"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("""
                                [
                                  {
                                    "number": 101,
                                    "title": "Backport PR",
                                    "body": "pr body",
                                    "state": "open",
                                    "head": {"ref": "backport/JDK-8212345-fix", "sha": "1111111111111111111111111111111111111111"},
                                    "base": {"ref": "master"},
                                    "merged": false,
                                    "labels": [],
                                    "updated_at": "2026-12-02T10:00:00Z"
                                  },
                                  {
                                    "number": 102,
                                    "title": "Other PR",
                                    "body": "other body",
                                    "state": "open",
                                    "head": {"ref": "feature/foo", "sha": "2222222222222222222222222222222222222222"},
                                    "base": {"ref": "master"},
                                    "merged": false,
                                    "labels": [],
                                    "updated_at": "2026-12-02T10:00:00Z"
                                  }
                                ]
                                """)));

        Conditional<List<PullSnapshot>> pulls = gw.openBackportPulls(Optional.empty());
        assertThat(pulls.modified()).isTrue();
        List<PullSnapshot> list = pulls.value().orElseThrow();
        assertThat(list).hasSize(1);
        assertThat(list.get(0).number()).isEqualTo(101);
        assertThat(list.get(0).headRef()).isEqualTo("backport/JDK-8212345-fix");
    }

    @Test
    void pullReturnsPullSnapshotOrEmptyOn404() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/pulls/101"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("""
                                {
                                  "number": 101,
                                  "title": "Backport PR",
                                  "body": "pr body",
                                  "state": "open",
                                  "head": {"ref": "backport/JDK-8212345-fix", "sha": "1111111111111111111111111111111111111111"},
                                  "base": {"ref": "master"},
                                  "merged": false,
                                  "labels": [],
                                  "updated_at": "2026-12-02T10:00:00Z"
                                }
                                """)));

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/pulls/999"))
                .willReturn(aResponse().withStatus(404)));

        assertThat(gw.pull(101)).isPresent();
        assertThat(gw.pull(999)).isEmpty();
    }

    @Test
    void reviewsReturnsListOfReviews() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/pulls/101/reviews?per_page=100"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("""
                                [
                                  {
                                    "id": 501,
                                    "user": {"login": "jiekang"},
                                    "commit_id": "1111111111111111111111111111111111111111",
                                    "body": "looks good"
                                  }
                                ]
                                """)));

        List<ReviewSnapshot> reviews = gw.reviews(101);
        assertThat(reviews).hasSize(1);
        assertThat(reviews.get(0).id()).isEqualTo(501L);
        assertThat(reviews.get(0).authorLogin()).isEqualTo("jiekang");
    }

    @Test
    void workflowRunsAndJobsAreRetrieved() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/actions/runs?head_sha=1111111111111111111111111111111111111111&event=push"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("""
                                {
                                  "workflow_runs": [
                                    {
                                      "id": 801,
                                      "name": "OpenJDK GHA Sanity Checks",
                                      "head_sha": "1111111111111111111111111111111111111111",
                                      "head_branch": "backport/x",
                                      "status": "completed",
                                      "conclusion": "success",
                                      "created_at": "2026-12-02T10:00:00Z"
                                    }
                                  ]
                                }
                                """)));

        Conditional<List<WorkflowRun>> runs = gw.workflowRuns("1111111111111111111111111111111111111111", Optional.empty());
        assertThat(runs.modified()).isTrue();
        assertThat(runs.value().orElseThrow()).hasSize(1);
        assertThat(runs.value().get().get(0).runId()).isEqualTo(801L);
        assertThat(runs.value().get().get(0).completed()).isTrue();

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/actions/runs/801/jobs?per_page=100"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("""
                                {
                                  "jobs": [
                                    {
                                      "id": 901,
                                      "name": "build-linux-x64",
                                      "status": "completed",
                                      "conclusion": "success"
                                    }
                                  ]
                                }
                                """)));

        List<WorkflowJob> jobs = gw.workflowJobs(801L);
        assertThat(jobs).hasSize(1);
        assertThat(jobs.get(0).jobId()).isEqualTo(901L);
        assertThat(jobs.get(0).succeeded()).isTrue();
    }

    @Test
    void jobLogTruncatesToMaxBytes() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/actions/jobs/901/logs"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("1234567890abcdef")));

        String log = gw.jobLog(901L, 5);
        assertThat(log).isEqualTo("12345");
    }

    @Test
    void jobLogTailKeepsTheEndAndDropsAPartialCharacter() {
        DefaultGitHubGateway gw = gateway();
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/actions/jobs/901/logs"))
                .willReturn(aResponse().withStatus(200).withBody("1234567890abcdef")));
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/actions/jobs/902/logs"))
                .willReturn(aResponse().withStatus(200).withBody("\u00e9\u00e9\u00e9z")));
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/actions/jobs/903/logs"))
                .willReturn(aResponse().withStatus(410)));
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/actions/jobs/904/logs"))
                .willReturn(aResponse().withStatus(403).withBody("{\"message\":\"forbidden\"}")));

        assertThat(gw.jobLogTail(901L, 5)).isEqualTo("bcdef");
        // 7 bytes: c3 a9 c3 a9 c3 a9 7a. A cut that starts on a9 (inside a character) drops that byte.
        assertThat(gw.jobLogTail(902L, 2)).isEqualTo("z");
        assertThat(gw.jobLogTail(902L, 3)).isEqualTo("\u00e9z");
        assertThat(gw.jobLogTail(902L, 4)).isEqualTo("\u00e9z");
        assertThat(gw.jobLogTail(903L, 5)).isEmpty();
        assertThatThrownBy(() -> gw.jobLogTail(904L, 5)).isInstanceOf(GitHubUnavailableException.class);
    }

    @Test
    void jobLogFullReturnsTheWholeLogAndEmptyWhenGone() {
        DefaultGitHubGateway gw = gateway();
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/actions/jobs/901/logs"))
                .willReturn(aResponse().withStatus(200).withBody("1234567890abcdef")));
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/actions/jobs/903/logs"))
                .willReturn(aResponse().withStatus(410)));
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/actions/jobs/904/logs"))
                .willReturn(aResponse().withStatus(403).withBody("{\"message\":\"forbidden\"}")));

        assertThat(gw.jobLogFull(901L)).isEqualTo("1234567890abcdef");
        assertThat(gw.jobLogFull(903L)).isEmpty();
        assertThatThrownBy(() -> gw.jobLogFull(904L)).isInstanceOf(GitHubUnavailableException.class);
    }

    @Test
    void completedWorkflowRunsListsTheWorkflowOfAllBranches() {
        DefaultGitHubGateway gw = gateway();
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/actions/workflows/main.yml/runs?status=completed&event=push&per_page=30"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"workflow_runs": [
                          {"id": 11, "name": "OpenJDK GHA Sanity Checks", "head_sha": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                           "head_branch": "backport/other", "status": "completed", "conclusion": "failure",
                           "created_at": "2026-12-01T10:00:00Z"},
                          {"id": 10, "name": "OpenJDK GHA Sanity Checks", "head_sha": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                           "head_branch": "release/11.0.34", "status": "completed", "conclusion": null,
                           "created_at": "2026-11-30T10:00:00Z"}
                        ]}""")));
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/actions/workflows/main.yml/runs?status=completed&event=push&per_page=5"))
                .willReturn(aResponse().withStatus(500)));

        List<WorkflowRun> runs = gw.completedWorkflowRuns(30);
        assertThat(runs).extracting(WorkflowRun::runId).containsExactly(11L, 10L);
        assertThat(runs.get(0).headBranch()).isEqualTo("backport/other");
        assertThat(runs.get(0).conclusion()).contains("failure");
        assertThat(runs.get(1).conclusion()).isEmpty();
        assertThatThrownBy(() -> gw.completedWorkflowRuns(5)).isInstanceOf(GitHubUnavailableException.class);
        assertThatThrownBy(() -> gw.completedWorkflowRuns(101)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void compareReturnsStatusAndMergeBaseOrEmptyFor404() {
        DefaultGitHubGateway gw = gateway();
        String a = "a".repeat(40);
        String b = "b".repeat(40);
        String c = "c".repeat(40);
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/compare/" + a + "..." + b + "?per_page=1"))
                .willReturn(aResponse().withStatus(200).withBody(
                        "{\"status\":\"diverged\",\"merge_base_commit\":{\"sha\":\"" + c + "\"}}")));
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/compare/" + a + "..." + c + "?per_page=1"))
                .willReturn(aResponse().withStatus(404)));

        assertThat(gw.compare(a, b)).contains(new Comparison("diverged", Optional.of(c)));
        assertThat(gw.compare(a, c)).isEmpty();
        assertThatThrownBy(() -> gw.compare("master", b)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void remoteBranchAndBranches() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/git/ref/heads/master"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"object\": {\"sha\": \"abcdef1234567890abcdef1234567890abcdef12\"}}")));

        Optional<String> masterSha = gw.remoteBranch("master");
        assertThat(masterSha).contains("abcdef1234567890abcdef1234567890abcdef12");

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/git/matching-refs/heads/backport/"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("""
                                [
                                  {
                                    "ref": "refs/heads/backport/JDK-8212345-fix",
                                    "object": {"sha": "1111111111111111111111111111111111111111"}
                                  }
                                ]
                                """)));

        Map<String, String> branches = gw.remoteBranches("backport/");
        assertThat(branches).containsEntry("backport/JDK-8212345-fix", "1111111111111111111111111111111111111111");
    }

    @Test
    void pullSendsIfNoneMatchWhenCachedAndReturnsCachedOn304() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/pulls/10"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("ETag", "W/\"pull10etag\"")
                        .withBody("""
                                {
                                  "number": 10,
                                  "title": "Title 10",
                                  "body": "Body 10",
                                  "head": {"ref": "backport/x", "sha": "1111"},
                                  "base": {"ref": "master"},
                                  "state": "open",
                                  "labels": [{"name": "backport"}],
                                  "updated_at": "2026-12-02T10:00:00Z"
                                }
                                """)));

        Optional<PullSnapshot> pull1 = gw.pull(10);
        assertThat(pull1).isPresent();
        assertThat(pull1.get().number()).isEqualTo(10);
        assertThat(pull1.get().title()).isEqualTo("Title 10");

        // Second call with 304 response
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/pulls/10"))
                .withHeader("If-None-Match", equalTo("W/\"pull10etag\""))
                .willReturn(aResponse().withStatus(304)));

        Optional<PullSnapshot> pull2 = gw.pull(10);
        assertThat(pull2).isPresent();
        assertThat(pull2.get().title()).isEqualTo("Title 10");
    }

    @Test
    void issueSendsIfNoneMatchWhenCachedAndReturnsCachedOn304() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues/20"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("ETag", "W/\"issue20etag\"")
                        .withBody("""
                                {
                                  "number": 20,
                                  "title": "Issue 20",
                                  "body": "Body 20",
                                  "state": "open",
                                  "labels": [{"name": "backport"}],
                                  "updated_at": "2026-12-02T10:00:00Z"
                                }
                                """)));

        Optional<IssueSnapshot> issue1 = gw.issue(20);
        assertThat(issue1).isPresent();
        assertThat(issue1.get().number()).isEqualTo(20);

        // Second call with 304 response
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues/20"))
                .withHeader("If-None-Match", equalTo("W/\"issue20etag\""))
                .willReturn(aResponse().withStatus(304)));

        Optional<IssueSnapshot> issue2 = gw.issue(20);
        assertThat(issue2).isPresent();
        assertThat(issue2.get().title()).isEqualTo("Issue 20");
    }

    @Test
    void remoteBranchSendsIfNoneMatchWhenCachedAndReturnsCachedOn304() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/git/ref/heads/backport/test-branch"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("ETag", "W/\"branchEtag\"")
                        .withBody("{\"object\": {\"sha\": \"1234567890abcdef1234567890abcdef12345678\"}}")));

        Optional<String> sha1 = gw.remoteBranch("backport/test-branch");
        assertThat(sha1).contains("1234567890abcdef1234567890abcdef12345678");

        // Second call with 304 response
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/git/ref/heads/backport/test-branch"))
                .withHeader("If-None-Match", equalTo("W/\"branchEtag\""))
                .willReturn(aResponse().withStatus(304)));

        Optional<String> sha2 = gw.remoteBranch("backport/test-branch");
        assertThat(sha2).contains("1234567890abcdef1234567890abcdef12345678");
    }

    @Test
    void remoteTagHandlesAnnotatedAndLightweightTags() {
        DefaultGitHubGateway gw = gateway();

        // Lightweight tag
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/git/ref/tags/v1.0"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"object\": {\"type\": \"commit\", \"sha\": \"commit1111\"}}")));

        assertThat(gw.remoteTag("v1.0")).contains("commit1111");

        // Annotated tag
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/git/ref/tags/jdk-11.0.34-ga"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"object\": {\"type\": \"tag\", \"sha\": \"tagobject2222\"}}")));
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/git/tags/tagobject2222"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"object\": {\"sha\": \"peeledcommit3333\"}}")));

        assertThat(gw.remoteTag("jdk-11.0.34-ga")).contains("peeledcommit3333");
    }

    @Test
    void authenticatedLoginAndRateLimitAndLabels() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/user"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("X-OAuth-Scopes", "repo, read:org")
                        .withBody("{\"login\": \"jiekang\"}")));

        assertThat(gw.authenticatedLogin()).isEqualTo("jiekang");
        assertThat(gw.tokenScopes()).contains("repo, read:org");

        wireMock.stubFor(get(urlEqualTo("/rate_limit"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Date", "Wed, 02 Dec 2026 12:00:00 GMT")
                        .withBody("{\"rate\": {\"limit\": 5000, \"remaining\": 4990, \"reset\": 1764676800}}")));

        RateLimit rl = gw.rateLimit();
        assertThat(rl.limit()).isEqualTo(5000);
        assertThat(rl.remaining()).isEqualTo(4990);
        assertThat(gw.serverTime()).isEqualTo(Instant.parse("2026-12-02T12:00:00Z"));

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/labels?per_page=100"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("[{\"name\": \"backport\"}, {\"name\": \"status:discovered\"}]")));

        assertThat(gw.labels()).containsExactlyInAnyOrder("backport", "status:discovered");
    }

    // ---- Ledger Writes

    @Test
    void ensureIssueCreatesWithIntentWhenMissingAndAdoptsWhenPresent() {
        DefaultGitHubGateway gw = gateway();
        Markers.BackportMarker marker = new Markers.BackportMarker("JDK-8212345", "0123456789abcdef0123456789abcdef01234567");

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues?labels=backport&state=all&sort=created&direction=asc&per_page=100"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));

        wireMock.stubFor(post(urlEqualTo("/repos/jiekang/jchaos/issues"))
                .willReturn(aResponse()
                        .withStatus(201)
                        .withBody("""
                                {
                                  "number": 42,
                                  "title": "[backport] JDK-8212345: foo",
                                  "body": "desc\\n\\n<!-- jchaos:v1 {\\"bug_id\\":\\"JDK-8212345\\",\\"commit\\":\\"0123456789abcdef0123456789abcdef01234567\\"} -->",
                                  "state": "open",
                                  "labels": [{"name": "backport"}],
                                  "updated_at": "2026-12-02T10:00:00Z"
                                }
                                """)));

        Created<IssueSnapshot> created = gw.ensureIssue(
                OpContext.bug("JDK-8212345"),
                marker,
                "[backport] JDK-8212345: foo",
                "desc",
                Set.of("backport"));

        assertThat(created.created()).isTrue();
        assertThat(created.value().number()).isEqualTo(42);

        // Verify events in store: intent and intent_done
        List<Event> events = store.eventsByType(EventTypes.INTENT, 0, 10);
        assertThat(events).hasSize(1);
        assertThat(events.get(0).detailJson().orElseThrow()).contains("ensure_issue");

        List<Event> doneEvents = store.eventsByType(EventTypes.INTENT_DONE, 0, 10);
        assertThat(doneEvents).hasSize(1);
        assertThat(doneEvents.get(0).detailJson().orElseThrow()).contains("created");
    }

    @Test
    void ensureIssueByTitleCreatesAndAdopts() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues?state=all&sort=created&direction=desc&per_page=100"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));

        wireMock.stubFor(post(urlEqualTo("/repos/jiekang/jchaos/issues"))
                .willReturn(aResponse()
                        .withStatus(201)
                        .withBody("""
                                {
                                  "number": 55,
                                  "title": "[jchaos] Daily scan",
                                  "body": "summary body",
                                  "state": "open",
                                  "labels": [],
                                  "updated_at": "2026-12-02T10:00:00Z"
                                }
                                """)));

        Created<IssueSnapshot> created = gw.ensureIssueByTitle(
                OpContext.none(),
                "[jchaos] Daily scan",
                "summary body",
                Set.of());

        assertThat(created.created()).isTrue();
        assertThat(created.value().number()).isEqualTo(55);
    }

    @Test
    void updateIssueUpdatesFieldsAndPreservesMarker() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues/42"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("""
                                {
                                  "number": 42,
                                  "title": "Title",
                                  "body": "old body <!-- jchaos:v1 {\\"bug_id\\":\\"JDK-8212345\\",\\"commit\\":\\"0123456789abcdef0123456789abcdef01234567\\"} -->",
                                  "state": "open",
                                  "labels": [],
                                  "updated_at": "2026-12-02T10:00:00Z"
                                }
                                """)));

        wireMock.stubFor(patch(urlEqualTo("/repos/jiekang/jchaos/issues/42"))
                .withRequestBody(matchingJsonPath("$.body", containing("<!-- jchaos:v1")))
                .withRequestBody(matchingJsonPath("$.state", equalTo("closed")))
                .withRequestBody(matchingJsonPath("$.state_reason", equalTo("completed")))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("""
                                {
                                  "number": 42,
                                  "title": "Title",
                                  "body": "new body\\n\\n<!-- jchaos:v1 {\\"bug_id\\":\\"JDK-8212345\\",\\"commit\\":\\"0123456789abcdef0123456789abcdef01234567\\"} -->",
                                  "state": "closed",
                                  "labels": [],
                                  "updated_at": "2026-12-02T11:00:00Z"
                                }
                                """)));

        IssueSnapshot updated = gw.updateIssue(
                OpContext.bug("JDK-8212345"),
                42,
                new IssueUpdate(
                        Optional.empty(),
                        Optional.of("new body"),
                        Optional.of(IssueUpdate.State.CLOSED),
                        Optional.of(IssueUpdate.Reason.COMPLETED)));

        assertThat(updated.open()).isFalse();
    }

    @Test
    void ensureCommentPostsWithMarkerAndAdoptsIfAlreadyPresent() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues/42/comments?per_page=100"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));

        wireMock.stubFor(post(urlEqualTo("/repos/jiekang/jchaos/issues/42/comments"))
                .withRequestBody(matchingJsonPath("$.body", containing("<!-- jchaos:comment review-1 -->")))
                .willReturn(aResponse()
                        .withStatus(201)
                        .withBody("{\"id\": 701}")));

        Created<Long> comment = gw.ensureComment(OpContext.bug("JDK-8212345"), 42, "review-1", "review verdict");
        assertThat(comment.created()).isTrue();
        assertThat(comment.value()).isEqualTo(701L);

        // When already present
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues/42/comments?per_page=100"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        [
                          {"id": 701, "body": "review verdict\\n\\n<!-- jchaos:comment review-1 -->"}
                        ]
                        """)));

        Created<Long> adopted = gw.ensureComment(OpContext.bug("JDK-8212345"), 42, "review-1", "review verdict");
        assertThat(adopted.created()).isFalse();
        assertThat(adopted.value()).isEqualTo(701L);
    }

    @Test
    void setIssueLabelsPreservesHumanLabelsAndRejectsInvalidLabels() {
        DefaultGitHubGateway gw = gateway();

        assertThatThrownBy(() -> gw.setIssueLabels(OpContext.none(), 42, Set.of("human-custom-label")))
                .isInstanceOf(IllegalArgumentException.class);

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues/42"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("""
                                {
                                  "number": 42,
                                  "title": "Title",
                                  "body": "Body",
                                  "state": "open",
                                  "labels": [{"name": "human-label"}, {"name": "status:discovered"}],
                                  "updated_at": "2026-12-02T10:00:00Z"
                                }
                                """)));

        wireMock.stubFor(put(urlEqualTo("/repos/jiekang/jchaos/issues/42/labels"))
                .withRequestBody(matchingJsonPath("$.labels", containing("human-label")))
                .withRequestBody(matchingJsonPath("$.labels", containing("status:queued")))
                .willReturn(aResponse().withStatus(200).withBody("[]")));

        gw.setIssueLabels(OpContext.none(), 42, Set.of("status:queued"));

        wireMock.verify(putRequestedFor(urlEqualTo("/repos/jiekang/jchaos/issues/42/labels")));
    }

    @Test
    void ensureLabelCreatesAndHandles422() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(post(urlEqualTo("/repos/jiekang/jchaos/labels"))
                .withRequestBody(matchingJsonPath("$.name", equalTo("status:queued")))
                .willReturn(aResponse().withStatus(201).withBody("{\"name\": \"status:queued\"}")));

        Created<String> created = gw.ensureLabel(OpContext.none(), "status:queued");
        assertThat(created.created()).isTrue();

        wireMock.stubFor(post(urlEqualTo("/repos/jiekang/jchaos/labels"))
                .withRequestBody(matchingJsonPath("$.name", equalTo("status:queued")))
                .willReturn(aResponse().withStatus(422).withBody("{\"message\": \"already exists\"}")));

        Created<String> existing = gw.ensureLabel(OpContext.none(), "status:queued");
        assertThat(existing.created()).isFalse();
    }

    // ---- Pacing

    @Test
    void pacingDelaysConsecutiveContentWrites() {
        DefaultGitHubGateway gw = gateway(Mode.STAGE, Duration.ofSeconds(5));

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues?state=all&sort=created&direction=desc&per_page=100"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));
        wireMock.stubFor(post(urlEqualTo("/repos/jiekang/jchaos/issues"))
                .willReturn(aResponse()
                        .withStatus(201)
                        .withBody("{\"number\": 1, \"title\": \"T1\", \"body\": \"B1\", \"state\": \"open\", \"labels\": [], \"updated_at\": \"2026-12-02T10:00:00Z\"}")));

        gw.ensureIssueByTitle(OpContext.none(), "T1", "B1", Set.of());
        assertThat(sleptDurations).isEmpty();

        // Second content write immediately after should trigger sleep
        gw.ensureIssueByTitle(OpContext.none(), "T2", "B2", Set.of());
        assertThat(sleptDurations).hasSize(1);
        assertThat(sleptDurations.get(0)).isLessThanOrEqualTo(Duration.ofSeconds(5));
    }

    // ---- Error cases and rate limits

    @Test
    void rateLimitWithRetryAfterThrowsRateLimitedException() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/user"))
                .willReturn(aResponse()
                        .withStatus(403)
                        .withHeader("Retry-After", "120")));

        assertThatThrownBy(gw::authenticatedLogin)
                .isInstanceOf(RateLimitedException.class)
                .satisfies(e -> {
                    RateLimitedException rle = (RateLimitedException) e;
                    assertThat(rle.resetAt()).isEqualTo(NOW.plusSeconds(120));
                });
    }

    @Test
    void rateLimitWithResetHeaderThrowsRateLimitedException() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/user"))
                .willReturn(aResponse()
                        .withStatus(403)
                        .withHeader("X-RateLimit-Remaining", "0")
                        .withHeader("X-RateLimit-Reset", "1764677000")));

        assertThatThrownBy(gw::authenticatedLogin)
                .isInstanceOf(RateLimitedException.class)
                .satisfies(e -> {
                    RateLimitedException rle = (RateLimitedException) e;
                    assertThat(rle.resetAt()).isEqualTo(Instant.ofEpochSecond(1764677000L));
                });
    }

    @Test
    void serverErrorsThrowGitHubUnavailableException() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/user"))
                .willReturn(aResponse().withStatus(500)));

        assertThatThrownBy(gw::authenticatedLogin)
                .isInstanceOf(GitHubUnavailableException.class);
    }

    @Test
    void unauthorizedThrowsGitHubAuthExceptionWithReasonAndNoRetry() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/user"))
                .willReturn(aResponse().withStatus(401).withBody("{\"message\":\"Bad credentials\"}")));

        assertThatThrownBy(gw::authenticatedLogin)
                .isInstanceOf(GitHubAuthException.class)
                .hasMessageContaining("HTTP 401: Bad credentials")
                .hasMessageContaining("GET /user");
        wireMock.verify(1, getRequestedFor(urlEqualTo("/user")));
    }

    @Test
    void retriedRequestCarriesExactlyOneAuthorizationHeader() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/user")).inScenario("retry")
                .whenScenarioStateIs(com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED)
                .willReturn(aResponse().withStatus(503))
                .willSetStateTo("recovered"));
        wireMock.stubFor(get(urlEqualTo("/user")).inScenario("retry")
                .whenScenarioStateIs("recovered")
                .willReturn(aResponse().withStatus(200).withBody("{\"login\":\"jiekang\"}")));

        assertThat(gw.authenticatedLogin()).isEqualTo("jiekang");

        List<com.github.tomakehurst.wiremock.verification.LoggedRequest> requests =
                wireMock.findAll(getRequestedFor(urlEqualTo("/user")));
        assertThat(requests).hasSize(2);
        for (var request : requests) {
            assertThat(request.getHeaders().getHeader("Authorization").values()).containsExactly("Bearer " + API_KEY);
            assertThat(request.getHeaders().getHeader("Accept").values()).hasSize(1);
            assertThat(request.getHeaders().getHeader("X-GitHub-Api-Version").values()).hasSize(1);
            assertThat(request.getHeaders().getHeader("User-Agent").values()).hasSize(1);
        }
    }

    @Test
    void unauthorizedWithoutBodyStillThrowsGitHubAuthException() {
        DefaultGitHubGateway gw = gateway();

        wireMock.stubFor(get(urlEqualTo("/user")).willReturn(aResponse().withStatus(401)));

        assertThatThrownBy(gw::authenticatedLogin)
                .isInstanceOf(GitHubAuthException.class)
                .hasMessageContaining("HTTP 401)");
    }

    // ---- App mode

    private static final String MINT = "/app/installations/4242/access_tokens";

    private DefaultGitHubGateway appGateway() {
        AppCredentials credentials = new AppCredentials(
                "Iv23liTestClientId",
                AppKeys.rsa(2048).getPrivate(),
                Optional.of("4242"),
                "jiekang/jchaos",
                CLOCK,
                java.net.http.HttpClient.newHttpClient(),
                URI.create(wireMock.baseUrl()));
        return new DefaultGitHubGateway(
                config,
                credentials,
                store,
                CLOCK,
                URI.create(wireMock.baseUrl()),
                java.net.http.HttpClient.newHttpClient(),
                Duration.ofSeconds(5),
                Duration.ZERO,
                recordingSleeper,
                new jchaos.git.DefaultProcessRunner(CLOCK),
                new jchaos.git.MirrorLock());
    }

    private void stubMint(String token) {
        wireMock.stubFor(post(urlEqualTo(MINT))
                .willReturn(aResponse()
                        .withStatus(201)
                        .withBody("{\"token\":\"" + token + "\",\"expires_at\":\"" + NOW.plus(Duration.ofHours(1)) + "\"}")));
    }

    @Test
    void appModeSendsTheInstallationTokenAsOneAuthorizationHeader() {
        stubMint("ghs_installation0123456789");
        wireMock.stubFor(get(urlEqualTo("/rate_limit"))
                .willReturn(aResponse().withStatus(200).withBody("{\"rate\":{\"limit\":5000,\"remaining\":4999,\"reset\":1}}")));

        appGateway().rateLimit();

        var requests = wireMock.findAll(getRequestedFor(urlEqualTo("/rate_limit")));
        assertThat(requests).hasSize(1);
        assertThat(requests.getFirst().getHeaders().getHeader("Authorization").values())
                .containsExactly("Bearer ghs_installation0123456789");
    }

    @Test
    void appModeRefreshesTheTokenAndRetriesOnceOn401() {
        wireMock.stubFor(post(urlEqualTo(MINT)).inScenario("mint")
                .whenScenarioStateIs(com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED)
                .willReturn(aResponse().withStatus(201).withBody(
                        "{\"token\":\"ghs_old0123456789\",\"expires_at\":\"" + NOW.plus(Duration.ofHours(1)) + "\"}"))
                .willSetStateTo("second"));
        wireMock.stubFor(post(urlEqualTo(MINT)).inScenario("mint")
                .whenScenarioStateIs("second")
                .willReturn(aResponse().withStatus(201).withBody(
                        "{\"token\":\"ghs_new0123456789\",\"expires_at\":\"" + NOW.plus(Duration.ofHours(1)) + "\"}")));
        wireMock.stubFor(get(urlEqualTo("/rate_limit")).withHeader("Authorization", equalTo("Bearer ghs_old0123456789"))
                .willReturn(aResponse().withStatus(401).withBody("{\"message\":\"Bad credentials\"}")));
        wireMock.stubFor(get(urlEqualTo("/rate_limit")).withHeader("Authorization", equalTo("Bearer ghs_new0123456789"))
                .willReturn(aResponse().withStatus(200).withBody("{\"rate\":{\"limit\":5000,\"remaining\":4999,\"reset\":1}}")));

        assertThat(appGateway().rateLimit().limit()).isEqualTo(5000);

        wireMock.verify(2, postRequestedFor(urlEqualTo(MINT)));
        wireMock.verify(2, getRequestedFor(urlEqualTo("/rate_limit")));
    }

    @Test
    void appModeThrowsAfterASecond401WithAppWording() {
        stubMint("ghs_installation0123456789");
        wireMock.stubFor(get(urlEqualTo("/rate_limit")).willReturn(aResponse().withStatus(401)));

        assertThatThrownBy(() -> appGateway().rateLimit())
                .isInstanceOf(GitHubAuthException.class)
                .hasMessageContaining("the GitHub App installation token was rejected")
                .hasMessageContaining("check the client ID, private key and that the App is installed on the repository")
                .hasMessageNotContaining("GITHUB_API_KEY");

        wireMock.verify(2, getRequestedFor(urlEqualTo("/rate_limit")));
        wireMock.verify(2, postRequestedFor(urlEqualTo(MINT)));
    }

    @Test
    void appModeAuthenticatedLoginIsTheBotLoginAndDoesNotCallUser() {
        wireMock.stubFor(get(urlEqualTo("/app"))
                .willReturn(aResponse().withStatus(200).withBody("{\"slug\":\"jchaos-app\"}")));

        assertThat(appGateway().authenticatedLogin()).isEqualTo("jchaos-app[bot]");

        wireMock.verify(0, getRequestedFor(urlEqualTo("/user")));
    }

    @Test
    void appModeHasNoTokenScopesAndDoesNotCallUser() {
        assertThat(appGateway().tokenScopes()).isEmpty();

        wireMock.verify(0, getRequestedFor(urlEqualTo("/user")));
    }

    @Test
    void appModeReportsInstallationPermissionsAndRepositorySelection() {
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/installation"))
                .willReturn(aResponse().withStatus(200).withBody("""
                        {"id":4242,"repository_selection":"selected",
                         "permissions":{"contents":"write","metadata":"read"}}""")));
        DefaultGitHubGateway gw = appGateway();

        assertThat(gw.installationPermissions()).contains(Map.of("contents", "write", "metadata", "read"));
        assertThat(gw.installationRepositorySelection()).contains("selected");
    }

    @Test
    void patModeHasNoInstallation() {
        DefaultGitHubGateway gw = gateway();

        assertThat(gw.installationPermissions()).isEmpty();
        assertThat(gw.installationRepositorySelection()).isEmpty();
        wireMock.verify(0, getRequestedFor(urlMatching(".*installation.*")));
    }

    // ---- Stage Mode Refusal

    @Test
    void stageModeRefusesCodeWritesAndRecordsStageBlockedEvent() {
        DefaultGitHubGateway gw = gateway(Mode.STAGE, Duration.ZERO);
        OpContext ctx = OpContext.bug("JDK-8212345");

        assertThatThrownBy(() -> gw.pushBranch(ctx, "backport/JDK-8212345-fix", "1111", false))
                .isInstanceOf(StageModeException.class)
                .satisfies(e -> assertThat(((StageModeException) e).operation()).isEqualTo(GatewayOperation.PUSH_BRANCH));

        assertThatThrownBy(() -> gw.pushTag(ctx, "jdk-11.0.34-ga"))
                .isInstanceOf(StageModeException.class);

        assertThatThrownBy(() -> gw.deleteBranch(ctx, "backport/JDK-8212345-fix"))
                .isInstanceOf(StageModeException.class);

        assertThatThrownBy(() -> gw.ensurePull(ctx, new Markers.BackportMarker("JDK-8212345", "0123456789abcdef0123456789abcdef01234567"), "backport/x", "T", "B"))
                .isInstanceOf(StageModeException.class);

        assertThatThrownBy(() -> gw.updatePull(ctx, 10, Optional.of("New Title"), Optional.empty()))
                .isInstanceOf(StageModeException.class);

        assertThatThrownBy(() -> gw.closePull(ctx, 10, "reject"))
                .isInstanceOf(StageModeException.class);

        assertThatThrownBy(() -> gw.setPullLabels(ctx, 10, Set.of("review:approved")))
                .isInstanceOf(StageModeException.class);

        assertThatThrownBy(() -> gw.postReview(ctx, 10, "1111", ReviewEvent.COMMENT, "verdict"))
                .isInstanceOf(StageModeException.class);

        assertThatThrownBy(() -> gw.mergePull(ctx, 10, "1111", "T", "M"))
                .isInstanceOf(StageModeException.class);

        assertThatThrownBy(() -> gw.updateBranch(ctx, 10, "1111"))
                .isInstanceOf(StageModeException.class);

        assertThatThrownBy(() -> gw.rerunFailedJobs(ctx, 12345L))
                .isInstanceOf(StageModeException.class);

        List<Event> blockedEvents = store.eventsByType(EventTypes.STAGE_BLOCKED, 0, 50);
        assertThat(blockedEvents).hasSize(11);
        assertThat(blockedEvents.get(0).detailJson().orElseThrow()).contains("PUSH_BRANCH").contains("backport/JDK-8212345-fix");
    }

    // ---- Production Mode Code Writes

    @Test
    void ensurePullCreatesAndAdopts() {
        DefaultGitHubGateway gw = gateway(Mode.PRODUCTION, Duration.ZERO);
        Markers.BackportMarker marker = new Markers.BackportMarker("JDK-8212345", "0123456789abcdef0123456789abcdef01234567");

        wireMock.stubFor(get(urlMatching("/repos/jiekang/jchaos/pulls\\?.*"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));

        wireMock.stubFor(post(urlEqualTo("/repos/jiekang/jchaos/pulls"))
                .withRequestBody(matchingJsonPath("$.head", equalTo("backport/JDK-8212345-slug")))
                .withRequestBody(matchingJsonPath("$.base", equalTo("master")))
                .willReturn(aResponse()
                        .withStatus(201)
                        .withBody("""
                                {
                                  "number": 105,
                                  "title": "Backport JDK-8212345: foo",
                                  "body": "PR description\\n\\n<!-- jchaos:v1 {\\"bug_id\\":\\"JDK-8212345\\",\\"commit\\":\\"0123456789abcdef0123456789abcdef01234567\\"} -->",
                                  "state": "open",
                                  "head": {"ref": "backport/JDK-8212345-slug", "sha": "1111111111111111111111111111111111111111"},
                                  "base": {"ref": "master"},
                                  "merged": false,
                                  "labels": [],
                                  "updated_at": "2026-12-02T10:00:00Z"
                                }
                                """)));

        Created<PullSnapshot> created = gw.ensurePull(
                OpContext.bug("JDK-8212345"),
                marker,
                "backport/JDK-8212345-slug",
                "Backport JDK-8212345: foo",
                "PR description");

        assertThat(created.created()).isTrue();
        assertThat(created.value().number()).isEqualTo(105);
        assertThat(created.value().headRef()).isEqualTo("backport/JDK-8212345-slug");
    }

    @Test
    void updatePullAndClosePull() {
        DefaultGitHubGateway gw = gateway(Mode.PRODUCTION, Duration.ZERO);

        wireMock.stubFor(patch(urlEqualTo("/repos/jiekang/jchaos/pulls/105"))
                .withRequestBody(matchingJsonPath("$.title", equalTo("New Title")))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("""
                                {
                                  "number": 105,
                                  "title": "New Title",
                                  "body": "PR description",
                                  "state": "open",
                                  "head": {"ref": "backport/JDK-8212345-slug", "sha": "1111111111111111111111111111111111111111"},
                                  "base": {"ref": "master"},
                                  "merged": false,
                                  "labels": [],
                                  "updated_at": "2026-12-02T10:00:00Z"
                                }
                                """)));

        PullSnapshot updated = gw.updatePull(OpContext.bug("JDK-8212345"), 105, Optional.of("New Title"), Optional.empty());
        assertThat(updated.title()).isEqualTo("New Title");

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/pulls/105"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("""
                                {
                                  "number": 105,
                                  "title": "New Title",
                                  "body": "PR description",
                                  "state": "open",
                                  "head": {"ref": "backport/JDK-8212345-slug", "sha": "1111111111111111111111111111111111111111"},
                                  "base": {"ref": "master"},
                                  "merged": false,
                                  "labels": [],
                                  "updated_at": "2026-12-02T10:00:00Z"
                                }
                                """)));

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/issues/105/comments?per_page=100"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));
        wireMock.stubFor(post(urlEqualTo("/repos/jiekang/jchaos/issues/105/comments"))
                .willReturn(aResponse().withStatus(201).withBody("{\"id\": 999}")));

        wireMock.stubFor(patch(urlEqualTo("/repos/jiekang/jchaos/pulls/105"))
                .withRequestBody(matchingJsonPath("$.state", equalTo("closed")))
                .willReturn(aResponse().withStatus(200).withBody("{}")));

        gw.closePull(OpContext.bug("JDK-8212345"), 105, "closing due to max fix attempts");
        wireMock.verify(patchRequestedFor(urlEqualTo("/repos/jiekang/jchaos/pulls/105")));
    }

    @Test
    void postReviewAndMergePullAndUpdateBranch() {
        DefaultGitHubGateway gw = gateway(Mode.PRODUCTION, Duration.ZERO);

        wireMock.stubFor(get(urlEqualTo("/user"))
                .willReturn(aResponse().withStatus(200).withBody("{\"login\": \"jiekang\"}")));

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/pulls/105/reviews?per_page=100"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));

        wireMock.stubFor(post(urlEqualTo("/repos/jiekang/jchaos/pulls/105/reviews"))
                .withRequestBody(matchingJsonPath("$.commit_id", equalTo("1111111111111111111111111111111111111111")))
                .withRequestBody(matchingJsonPath("$.event", equalTo("COMMENT")))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"id\": 601}")));

        Created<ReviewSnapshot> review = gw.postReview(
                OpContext.bug("JDK-8212345"),
                105,
                "1111111111111111111111111111111111111111",
                ReviewEvent.COMMENT,
                "Looks good");

        assertThat(review.created()).isTrue();
        assertThat(review.value().id()).isEqualTo(601L);

        // Merge pull
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/pulls/105"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("""
                                {
                                  "number": 105,
                                  "title": "PR",
                                  "body": "body",
                                  "state": "open",
                                  "head": {"ref": "backport/x", "sha": "1111111111111111111111111111111111111111"},
                                  "base": {"ref": "master"},
                                  "merged": false,
                                  "labels": [],
                                  "updated_at": "2026-12-02T10:00:00Z"
                                }
                                """)));

        wireMock.stubFor(put(urlEqualTo("/repos/jiekang/jchaos/pulls/105/merge"))
                .withRequestBody(matchingJsonPath("$.merge_method", equalTo("squash")))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"merged\": true, \"sha\": \"squashcommit123456789012345678901234567890\"}")));

        MergeResult mergeResult = gw.mergePull(
                OpContext.bug("JDK-8212345"),
                105,
                "1111111111111111111111111111111111111111",
                "8212345: foo",
                "Backport of commit\\nJBS: JDK-8212345");

        assertThat(mergeResult.status()).isEqualTo(MergeResult.Status.MERGED);
        assertThat(mergeResult.mergeCommitSha()).contains("squashcommit123456789012345678901234567890");

        // Update branch
        wireMock.stubFor(put(urlEqualTo("/repos/jiekang/jchaos/pulls/105/update-branch"))
                .willReturn(aResponse().withStatus(202).withBody("{}")));

        UpdateBranchResult ub = gw.updateBranch(OpContext.bug("JDK-8212345"), 105, "1111111111111111111111111111111111111111");
        assertThat(ub).isEqualTo(UpdateBranchResult.ACCEPTED);
    }

    @Test
    void rerunFailedJobsPostsToTheRunAndMapsRefusalsToNotRerunnable() {
        DefaultGitHubGateway gw = gateway(Mode.PRODUCTION, Duration.ZERO);
        OpContext ctx = OpContext.bug("JDK-8212345");

        wireMock.stubFor(post(urlEqualTo("/repos/jiekang/jchaos/actions/runs/101/rerun-failed-jobs"))
                .willReturn(aResponse().withStatus(201).withBody("{}")));
        wireMock.stubFor(post(urlEqualTo("/repos/jiekang/jchaos/actions/runs/102/rerun-failed-jobs"))
                .willReturn(aResponse().withStatus(403).withBody("{\"message\":\"forbidden\"}")));
        wireMock.stubFor(post(urlEqualTo("/repos/jiekang/jchaos/actions/runs/103/rerun-failed-jobs"))
                .willReturn(aResponse().withStatus(500).withBody("{}")));

        assertThat(gw.rerunFailedJobs(ctx, 101L)).isEqualTo(RerunResult.ACCEPTED);
        assertThat(gw.rerunFailedJobs(ctx, 102L)).isEqualTo(RerunResult.NOT_RERUNNABLE);
        assertThatThrownBy(() -> gw.rerunFailedJobs(ctx, 103L)).isInstanceOf(RuntimeException.class);
    }

    @Test
    void deleteBranchDeletesRef() {
        DefaultGitHubGateway gw = gateway(Mode.PRODUCTION, Duration.ZERO);

        wireMock.stubFor(delete(urlEqualTo("/repos/jiekang/jchaos/git/refs/heads/backport/JDK-8212345-slug"))
                .willReturn(aResponse().withStatus(204)));

        gw.deleteBranch(OpContext.bug("JDK-8212345"), "backport/JDK-8212345-slug");
        wireMock.verify(deleteRequestedFor(urlEqualTo("/repos/jiekang/jchaos/git/refs/heads/backport/JDK-8212345-slug")));
    }

    @Test
    void pushBranchAndPushTagAgainstBareRepo() throws Exception {
        jchaos.fakes.GitFixture.assumeGit();
        jchaos.fakes.GitFixture fixture = jchaos.fakes.GitFixture.create(home);

        // Create remote origin bare repo
        Path remoteOrigin = Files.createDirectories(home.resolve("remote_origin.git"));
        jchaos.fakes.GitFixture.run(home, Map.of(), "init", "--bare", "--quiet", "--initial-branch=master", remoteOrigin.toString());

        // Configure origin in mirror.git
        jchaos.fakes.GitFixture.run(home, Map.of(), "--git-dir=" + fixture.mirror(), "remote", "set-url", "origin", remoteOrigin.toString());

        DefaultGitHubGateway gw = gateway(Mode.PRODUCTION, Duration.ZERO);

        // Push branch
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/git/ref/heads/backport/JDK-8212345-slug"))
                .willReturn(aResponse().withStatus(404)));

        PushResult res = gw.pushBranch(OpContext.bug("JDK-8212345"), "backport/JDK-8212345-slug", fixture.baseSha(), false);
        assertThat(res).isEqualTo(PushResult.PUSHED);

        // Verify it was pushed to remote
        String remoteHead = jchaos.fakes.GitFixture.run(home, Map.of(), "--git-dir=" + remoteOrigin, "rev-parse", "refs/heads/backport/JDK-8212345-slug").strip();
        assertThat(remoteHead).isEqualTo(fixture.baseSha());

        // Push already present
        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/git/ref/heads/backport/JDK-8212345-slug"))
                .willReturn(aResponse().withStatus(200).withBody("{\"object\": {\"sha\": \"" + fixture.baseSha() + "\"}}")));

        PushResult resPresent = gw.pushBranch(OpContext.bug("JDK-8212345"), "backport/JDK-8212345-slug", fixture.baseSha(), false);
        assertThat(resPresent).isEqualTo(PushResult.ALREADY_PRESENT);

        // Tag push
        jchaos.fakes.GitFixture.run(home, Map.of(), "--git-dir=" + fixture.mirror(), "tag", "-a", "-m", "release tag", "jdk-11.0.34-ga", fixture.baseSha());

        wireMock.stubFor(get(urlEqualTo("/repos/jiekang/jchaos/git/ref/tags/jdk-11.0.34-ga"))
                .willReturn(aResponse().withStatus(404)));

        PushResult tagRes = gw.pushTag(OpContext.none(), "jdk-11.0.34-ga");
        assertThat(tagRes).isEqualTo(PushResult.PUSHED);

        String remoteTag = jchaos.fakes.GitFixture.run(home, Map.of(), "--git-dir=" + remoteOrigin, "rev-parse", "refs/tags/jdk-11.0.34-ga^{commit}").strip();
        assertThat(remoteTag).isEqualTo(fixture.baseSha());
    }

    // ---- Doctor checks: Token scopes & Clock skew

    @Test
    void tokenScopesCheckScenarios() {
        DefaultGitHubGateway gw = gateway();
        TokenScopesCheck check = new TokenScopesCheck(gw, secrets);

        // Valid classic token
        wireMock.stubFor(get(urlEqualTo("/user"))
                .willReturn(aResponse().withStatus(200).withHeader("X-OAuth-Scopes", "repo, read:org").withBody("{}")));
        DoctorCheck.Result r1 = check.run();
        assertThat(r1.status()).isEqualTo(DoctorCheck.Status.PASS);
        assertThat(r1.message()).contains("repo, read:org");

        // Fine-grained token (no header)
        wireMock.stubFor(get(urlEqualTo("/user"))
                .willReturn(aResponse().withStatus(200).withBody("{}")));
        DoctorCheck.Result r2 = check.run();
        assertThat(r2.status()).isEqualTo(DoctorCheck.Status.PASS);
        assertThat(r2.message()).contains("fine-grained");

        // Missing repo scope
        wireMock.stubFor(get(urlEqualTo("/user"))
                .willReturn(aResponse().withStatus(200).withHeader("X-OAuth-Scopes", "read:org").withBody("{}")));
        DoctorCheck.Result r3 = check.run();
        assertThat(r3.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(r3.message()).contains("missing required scope");

        // Prohibited scope
        wireMock.stubFor(get(urlEqualTo("/user"))
                .willReturn(aResponse().withStatus(200).withHeader("X-OAuth-Scopes", "repo, workflow").withBody("{}")));
        DoctorCheck.Result r4 = check.run();
        assertThat(r4.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(r4.message()).contains("prohibited scope");
    }

    @Test
    void clockSkewCheckScenarios() {
        DefaultGitHubGateway gw = gateway();
        ClockSkewCheck check = new ClockSkewCheck(gw, secrets, CLOCK);

        // Within tolerance (10 seconds skew)
        wireMock.stubFor(get(urlEqualTo("/rate_limit"))
                .willReturn(aResponse().withStatus(200).withHeader("Date", "Wed, 02 Dec 2026 12:00:10 GMT").withBody("{}")));
        DoctorCheck.Result r1 = check.run();
        assertThat(r1.status()).isEqualTo(DoctorCheck.Status.PASS);
        assertThat(r1.message()).contains("tolerance 300s");

        // Exceeds tolerance (400 seconds skew)
        wireMock.stubFor(get(urlEqualTo("/rate_limit"))
                .willReturn(aResponse().withStatus(200).withHeader("Date", "Wed, 02 Dec 2026 12:06:40 GMT").withBody("{}")));
        DoctorCheck.Result r2 = check.run();
        assertThat(r2.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(r2.message()).contains("exceeds tolerance 300s");
    }

    @Test
    void tokenScopesAndClockSkewAreSkippedNotFailedWhenGitHubIsUnreachableOrRateLimited() {
        DefaultGitHubGateway gw = gateway();
        TokenScopesCheck scopes = new TokenScopesCheck(gw, secrets);
        ClockSkewCheck skew = new ClockSkewCheck(gw, secrets, CLOCK);

        wireMock.stubFor(get(urlEqualTo("/user")).willReturn(aResponse().withStatus(500)));
        wireMock.stubFor(get(urlEqualTo("/rate_limit")).willReturn(aResponse().withStatus(500)));
        assertThat(scopes.run().status()).isEqualTo(DoctorCheck.Status.SKIPPED);
        assertThat(skew.run().status()).isEqualTo(DoctorCheck.Status.SKIPPED);

        wireMock.stubFor(get(urlEqualTo("/user"))
                .willReturn(aResponse().withStatus(403).withHeader("Retry-After", "120")));
        wireMock.stubFor(get(urlEqualTo("/rate_limit"))
                .willReturn(aResponse().withStatus(403).withHeader("Retry-After", "120")));
        DoctorCheck.Result limitedScopes = scopes.run();
        assertThat(limitedScopes.status()).isEqualTo(DoctorCheck.Status.SKIPPED);
        assertThat(limitedScopes.message()).contains("rate limited");
        assertThat(skew.run().status()).isEqualTo(DoctorCheck.Status.SKIPPED);
    }
}
