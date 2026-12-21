package jchaos.fakes;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import jchaos.config.EnvSecrets;
import jchaos.config.JchaosConfig;
import jchaos.github.DefaultGitHubGateway;
import jchaos.store.StateStore;

/**
 * A WireMock server that stands in for the GitHub API of {@code jiekang/jchaos}, with stubs for the reads of the CI
 * evidence, and a {@link DefaultGitHubGateway} that talks to it.
 */
public final class WireMockGitHub implements AutoCloseable {

    public static final String REPO = "/repos/jiekang/jchaos";
    public static final String WORKFLOW_RUNS = REPO + "/actions/workflows/main.yml/runs";

    private final WireMockServer server;

    public WireMockGitHub() {
        server = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        server.start();
    }

    public DefaultGitHubGateway gateway(JchaosConfig config, StateStore store, Clock clock) {
        return new DefaultGitHubGateway(
                config,
                new EnvSecrets(Map.of("GITHUB_API_KEY", "ghp_0123456789abcdefABCDEF", "BOB_API_KEY", "bob-secret")),
                store,
                clock,
                URI.create(server.baseUrl()),
                HttpClient.newHttpClient(),
                Duration.ofSeconds(5),
                Duration.ZERO,
                d -> {});
    }

    /** The number of requests received whose URL is exactly {@code url}. */
    public int requests(String url) {
        return server.findAll(getRequestedFor(urlEqualTo(url))).size();
    }

    /** The number of requests received, of any URL. */
    public int requests() {
        return server.getAllServeEvents().size();
    }

    public void resetRequests() {
        server.resetRequests();
    }

    // ---- stubs

    public void json(String path, int status, String body) {
        server.stubFor(get(urlEqualTo(path)).willReturn(aResponse().withStatus(status).withBody(body)));
    }

    /** {@code git/ref/heads/<name>} is {@code sha}. */
    public void branch(String name, String sha) {
        json(REPO + "/git/ref/heads/" + name, 200, "{\"object\":{\"sha\":\"" + sha + "\"}}");
    }

    /** The jobs of a run, each {@code "id|name|conclusion"}. */
    public void jobs(long runId, String... jobs) {
        StringBuilder body = new StringBuilder("{\"jobs\":[");
        for (int i = 0; i < jobs.length; i++) {
            String[] parts = jobs[i].split("\\|");
            if (i > 0) {
                body.append(',');
            }
            body.append("{\"id\":")
                    .append(parts[0])
                    .append(",\"name\":\"")
                    .append(parts[1])
                    .append("\",\"status\":\"completed\",\"conclusion\":\"")
                    .append(parts[2])
                    .append("\"}");
        }
        body.append("]}");
        json(REPO + "/actions/runs/" + runId + "/jobs?per_page=100", 200, body.toString());
    }

    public void log(long jobId, String text) {
        json(REPO + "/actions/jobs/" + jobId + "/logs", 200, text);
    }

    /** The completed runs of the workflow, newest first, each {@code "id|branch|sha"} (all {@code failure}). */
    public void completed(int limit, String... runs) {
        StringBuilder body = new StringBuilder("{\"workflow_runs\":[");
        for (int i = 0; i < runs.length; i++) {
            String[] parts = runs[i].split("\\|");
            if (i > 0) {
                body.append(',');
            }
            body.append("{\"id\":")
                    .append(parts[0])
                    .append(",\"name\":\"OpenJDK GHA Sanity Checks\",\"head_branch\":\"")
                    .append(parts[1])
                    .append("\",\"head_sha\":\"")
                    .append(parts[2])
                    .append("\",\"status\":\"completed\",\"conclusion\":\"failure\",")
                    .append("\"created_at\":\"2026-12-01T10:00:00Z\"}");
        }
        body.append("]}");
        json(WORKFLOW_RUNS + "?status=completed&event=push&per_page=" + limit, 200, body.toString());
    }

    /** {@code compare/<base>...<head>} has this {@code status} and merge base. */
    public void compare(String base, String head, String status, String mergeBase) {
        json(
                REPO + "/compare/" + base + "..." + head + "?per_page=1",
                200,
                "{\"status\":\"" + status + "\",\"merge_base_commit\":{\"sha\":\"" + mergeBase + "\"}}");
    }

    /** {@code pulls/<number>} is a PR with this head. */
    public void pull(int number, String headSha, boolean open) {
        json(
                REPO + "/pulls/" + number,
                200,
                "{\"number\":" + number + ",\"title\":\"t\",\"body\":\"\",\"state\":\"" + (open ? "open" : "closed")
                        + "\",\"head\":{\"ref\":\"backport/JDK-8000001-x\",\"sha\":\"" + headSha
                        + "\"},\"base\":{\"ref\":\"master\"},\"labels\":[],\"updated_at\":\"2026-12-01T10:00:00Z\"}");
    }

    /** Every request of the path (any query) answers with this status, for the error cases. */
    public void failAll(int status) {
        server.stubFor(get(urlPathMatching(".*")).atPriority(10).willReturn(aResponse().withStatus(status)));
    }

    @Override
    public void close() {
        server.stop();
    }
}
