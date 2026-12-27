package jchaos.github;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jchaos.config.EnvSecrets;
import jchaos.config.JchaosConfig;
import jchaos.config.Mode;
import jchaos.ops.SecretRedactor;
import jchaos.store.Durability;
import jchaos.store.EventTypes;
import jchaos.store.Intent;
import jchaos.store.NewEvent;
import jchaos.store.StateStore;

/**
 * Standard REST implementation of {@link GitHubGateway} (architecture 3.2, 4.3, 4.4, 11).
 */
@ApplicationScoped
public class DefaultGitHubGateway implements GitHubGateway {

    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration DEFAULT_PACING = Duration.ofSeconds(5);
    public static final int DEFAULT_MAX_RETRIES = 2;

    private static final String API_VERSION = "2022-11-28";
    private static final String USER_AGENT = "jchaos-daemon";
    private static final Pattern COMMIT_PATTERN = Pattern.compile("^[0-9a-f]{7,40}$");
    private static final Pattern NEXT_LINK_PATTERN = Pattern.compile("<([^>]+)>;\\s*rel=\"next\"");
    private static final Pattern COMMENT_DEDUPE_PATTERN = Pattern.compile("<!-- jchaos:comment ([^\\r\\n]+?) -->");

    @FunctionalInterface
    public interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    private final HttpClient httpClient;
    private final ObjectMapper json;
    private final JchaosConfig config;
    private final GitHubCredentials credentials;
    private final StateStore store;
    private final Clock clock;
    private final URI apiBaseUri;
    private final RefAllowlist refAllowlist;
    private final Duration requestTimeout;
    private final Duration pacing;
    private final Sleeper sleeper;
    private final AtomicReference<Instant> lastContentWriteTime;
    private final SecretRedactor redactor;
    private final jchaos.git.ProcessRunner runner;
    private final jchaos.git.MirrorLock lock;

    private record CachedEntry<T>(String etag, T value) {}
    private final Map<Integer, CachedEntry<IssueSnapshot>> issueEtagCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Integer, CachedEntry<PullSnapshot>> pullEtagCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, CachedEntry<String>> remoteBranchEtagCache = new java.util.concurrent.ConcurrentHashMap<>();

    @Inject
    public DefaultGitHubGateway(
            JchaosConfig config,
            GitHubCredentials credentials,
            StateStore store,
            Clock clock,
            jchaos.git.ProcessRunner runner,
            jchaos.git.MirrorLock lock) {
        this(
                config,
                credentials,
                store,
                clock,
                URI.create("https://api.github.com"),
                HttpClient.newBuilder()
                        .connectTimeout(DEFAULT_CONNECT_TIMEOUT)
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .build(),
                DEFAULT_REQUEST_TIMEOUT,
                DEFAULT_PACING,
                d -> Thread.sleep(d.toMillis()),
                runner,
                lock);
    }

    public DefaultGitHubGateway(
            JchaosConfig config,
            EnvSecrets secrets,
            StateStore store,
            Clock clock,
            jchaos.git.ProcessRunner runner,
            jchaos.git.MirrorLock lock) {
        this(config, secrets, store, clock, URI.create("https://api.github.com"), runner, lock);
    }

    public DefaultGitHubGateway(
            JchaosConfig config,
            EnvSecrets secrets,
            StateStore store,
            Clock clock) {
        this(config, secrets, store, clock, URI.create("https://api.github.com"));
    }

    public DefaultGitHubGateway(
            JchaosConfig config,
            EnvSecrets secrets,
            StateStore store,
            Clock clock,
            URI apiBaseUri) {
        this(
                config,
                secrets,
                store,
                clock,
                apiBaseUri,
                HttpClient.newBuilder()
                        .connectTimeout(DEFAULT_CONNECT_TIMEOUT)
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .build(),
                DEFAULT_REQUEST_TIMEOUT,
                DEFAULT_PACING,
                d -> Thread.sleep(d.toMillis()),
                new jchaos.git.DefaultProcessRunner(clock),
                new jchaos.git.MirrorLock());
    }

    public DefaultGitHubGateway(
            JchaosConfig config,
            EnvSecrets secrets,
            StateStore store,
            Clock clock,
            URI apiBaseUri,
            jchaos.git.ProcessRunner runner,
            jchaos.git.MirrorLock lock) {
        this(
                config,
                secrets,
                store,
                clock,
                apiBaseUri,
                HttpClient.newBuilder()
                        .connectTimeout(DEFAULT_CONNECT_TIMEOUT)
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .build(),
                DEFAULT_REQUEST_TIMEOUT,
                DEFAULT_PACING,
                d -> Thread.sleep(d.toMillis()),
                runner,
                lock);
    }

    public DefaultGitHubGateway(
            JchaosConfig config,
            EnvSecrets secrets,
            StateStore store,
            Clock clock,
            URI apiBaseUri,
            HttpClient httpClient,
            Duration requestTimeout,
            Duration pacing,
            Sleeper sleeper) {
        this(
                config,
                secrets,
                store,
                clock,
                apiBaseUri,
                httpClient,
                requestTimeout,
                pacing,
                sleeper,
                new jchaos.git.DefaultProcessRunner(clock),
                new jchaos.git.MirrorLock());
    }

    public DefaultGitHubGateway(
            JchaosConfig config,
            EnvSecrets secrets,
            StateStore store,
            Clock clock,
            URI apiBaseUri,
            HttpClient httpClient,
            Duration requestTimeout,
            Duration pacing,
            Sleeper sleeper,
            jchaos.git.ProcessRunner runner,
            jchaos.git.MirrorLock lock) {
        this(
                config,
                new PatCredentials(secrets),
                store,
                clock,
                apiBaseUri,
                httpClient,
                requestTimeout,
                pacing,
                sleeper,
                runner,
                lock);
    }

    public DefaultGitHubGateway(
            JchaosConfig config,
            GitHubCredentials credentials,
            StateStore store,
            Clock clock,
            URI apiBaseUri,
            HttpClient httpClient,
            Duration requestTimeout,
            Duration pacing,
            Sleeper sleeper,
            jchaos.git.ProcessRunner runner,
            jchaos.git.MirrorLock lock) {
        this.config = config;
        this.credentials = credentials;
        this.store = store;
        this.clock = clock;
        this.apiBaseUri = normalizeBaseUri(apiBaseUri);
        this.httpClient = httpClient;
        this.requestTimeout = requestTimeout;
        this.pacing = pacing;
        this.sleeper = sleeper;
        this.runner = runner;
        this.lock = lock;
        this.json = new ObjectMapper();
        this.refAllowlist = new RefAllowlist(config);
        this.lastContentWriteTime = new AtomicReference<>();
        this.redactor = SecretRedactor.forEnvironment(System.getenv());
    }

    private static URI normalizeBaseUri(URI uri) {
        String s = uri.toString();
        if (s.endsWith("/")) {
            return URI.create(s.substring(0, s.length() - 1));
        }
        return uri;
    }

    private String repoSlug() {
        return RefAllowlist.requireValidSlug(config.repo().slug());
    }

    private String token() {
        return credentials.token();
    }

    // ---- Pacing

    private void pace() {
        if (pacing.isZero() || pacing.isNegative()) {
            return;
        }
        synchronized (lastContentWriteTime) {
            Instant last = lastContentWriteTime.get();
            if (last != null) {
                Instant now = clock.instant();
                Duration elapsed = Duration.between(last, now);
                if (elapsed.compareTo(pacing) < 0) {
                    Duration toSleep = pacing.minus(elapsed);
                    try {
                        sleeper.sleep(toSleep);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException("interrupted during write pacing", e);
                    }
                }
            }
            lastContentWriteTime.set(clock.instant());
        }
    }

    // ---- Stage Mode Check

    private void refuseIfStageMode(GatewayOperation operation, OpContext ctx, String target) {
        if (config.mode() == Mode.STAGE) {
            if (store != null) {
                store.run(Durability.FULL, writer -> {
                    writer.appendEvent(new NewEvent(EventTypes.STAGE_BLOCKED, ctx.bugId(), ctx.jobId(), Map.of())
                            .with("operation", operation.name())
                            .with("target", target));
                });
            }
            throw new StageModeException(operation);
        }
    }

    // ---- HTTP Execution and Error Handling

    private record ApiResponse(int statusCode, HttpHeaders headers, String body) {}

    private ApiResponse send(HttpRequest.Builder requestBuilder) {
        return send(requestBuilder, 0, false);
    }

    private ApiResponse send(HttpRequest.Builder requestBuilder, int retryCount, boolean tokenRefreshed) {
        requestBuilder.timeout(requestTimeout);
        requestBuilder.setHeader("Authorization", "Bearer " + token());
        requestBuilder.setHeader("Accept", "application/vnd.github+json");
        requestBuilder.setHeader("X-GitHub-Api-Version", API_VERSION);
        requestBuilder.setHeader("User-Agent", USER_AGENT);

        HttpRequest request = requestBuilder.build();
        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            if (retryCount < DEFAULT_MAX_RETRIES) {
                try {
                    Thread.sleep(200L * (retryCount + 1));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new GitHubUnavailableException("interrupted during retry", ie);
                }
                return send(requestBuilder, retryCount + 1, tokenRefreshed);
            }
            throw new GitHubUnavailableException("failed to communicate with GitHub: " + redactor.redact(e.getMessage()), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GitHubUnavailableException("HTTP request interrupted", e);
        }

        int status = response.statusCode();
        if (status >= 500 && status <= 599) {
            if (retryCount < DEFAULT_MAX_RETRIES) {
                try {
                    Thread.sleep(200L * (retryCount + 1));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new GitHubUnavailableException("interrupted during retry", ie);
                }
                return send(requestBuilder, retryCount + 1, tokenRefreshed);
            }
            throw new GitHubUnavailableException("GitHub server error: HTTP " + status, null);
        }

        if (status == 401) {
            if (credentials.kind() == GitHubCredentials.Kind.APP) {
                if (!tokenRefreshed) {
                    // a revoked or early-expired installation token: mint a new one and retry once
                    credentials.invalidate();
                    return send(requestBuilder, retryCount, true);
                }
                throw new GitHubAuthException("the GitHub App installation token was rejected (HTTP 401"
                        + githubReason(response.body()) + ") for " + request.method() + " " + request.uri().getPath()
                        + "; check the client ID, private key and that the App is installed on the repository");
            }
            throw new GitHubAuthException("GitHub rejected the API token (HTTP 401"
                    + githubReason(response.body()) + ") for " + request.method() + " " + request.uri().getPath()
                    + "; GITHUB_API_KEY may be expired, revoked or malformed, and the daemon reads it only at start");
        }

        if (status == 403 || status == 429) {
            checkRateLimit(response);
        }

        return new ApiResponse(status, response.headers(), response.body());
    }

    /** GitHub's own {@code message} for an error response, as {@code ": <message>"}, or empty when there is none. */
    private String githubReason(String body) {
        try {
            String message = parseJson(body).path("message").asText("");
            return message.isBlank() ? "" : ": " + redactor.redact(message);
        } catch (RuntimeException e) {
            return "";
        }
    }

    private void checkRateLimit(HttpResponse<?> response) {
        HttpHeaders headers = response.headers();
        Optional<String> retryAfter = headers.firstValue("Retry-After");
        Optional<String> remaining = headers.firstValue("X-RateLimit-Remaining");
        Optional<String> reset = headers.firstValue("X-RateLimit-Reset");

        if (retryAfter.isPresent()) {
            try {
                long seconds = Long.parseLong(retryAfter.get().trim());
                Instant resetAt = clock.instant().plusSeconds(seconds);
                throw new RateLimitedException(resetAt);
            } catch (NumberFormatException ignored) {
            }
        }
        if (remaining.isPresent() && "0".equals(remaining.get().trim()) && reset.isPresent()) {
            try {
                long epoch = Long.parseLong(reset.get().trim());
                throw new RateLimitedException(Instant.ofEpochSecond(epoch));
            } catch (NumberFormatException ignored) {
            }
        }
    }

    private JsonNode parseJson(String text) {
        if (text == null || text.isBlank()) {
            return json.nullNode();
        }
        try {
            return json.readTree(text);
        } catch (JsonProcessingException e) {
            throw new RuntimeException("failed to parse GitHub JSON response", e);
        }
    }

    private URI uri(String path) {
        return URI.create(apiBaseUri + (path.startsWith("/") ? path : "/" + path));
    }

    private Optional<String> extractNextLink(HttpHeaders headers) {
        List<String> linkHeaders = headers.allValues("Link");
        for (String linkHeader : linkHeaders) {
            for (String part : linkHeader.split(",")) {
                Matcher matcher = NEXT_LINK_PATTERN.matcher(part.trim());
                if (matcher.find()) {
                    return Optional.of(matcher.group(1));
                }
            }
        }
        return Optional.empty();
    }

    // ---- Reads

    @Override
    public Conditional<List<IssueSnapshot>> backportIssues(Optional<Instant> since, Optional<String> etag) {
        StringBuilder path = new StringBuilder("/repos/")
                .append(repoSlug())
                .append("/issues?labels=backport&state=all&per_page=100");
        since.ifPresent(inst -> path.append("&since=").append(URLEncoder.encode(inst.toString(), StandardCharsets.UTF_8)));

        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path.toString())).GET();
        etag.ifPresent(tag -> builder.header("If-None-Match", tag));

        ApiResponse first = send(builder);
        if (first.statusCode() == 304) {
            return new Conditional<>(Optional.empty(), etag);
        }
        if (first.statusCode() != 200) {
            throw new RuntimeException("unexpected status listing backport issues: " + first.statusCode());
        }

        Optional<String> newEtag = first.headers().firstValue("ETag");
        List<IssueSnapshot> result = new ArrayList<>();
        collectIssues(first.body(), result);

        Optional<String> nextUri = extractNextLink(first.headers());
        while (nextUri.isPresent()) {
            ApiResponse page = send(HttpRequest.newBuilder(URI.create(nextUri.get())).GET());
            if (page.statusCode() == 200) {
                collectIssues(page.body(), result);
                nextUri = extractNextLink(page.headers());
            } else {
                break;
            }
        }

        return new Conditional<>(Optional.of(result), newEtag);
    }

    private void collectIssues(String body, List<IssueSnapshot> target) {
        JsonNode node = parseJson(body);
        if (node.isArray()) {
            for (JsonNode item : node) {
                // Ignore pull requests returned by /issues endpoint
                if (item.has("pull_request")) {
                    continue;
                }
                target.add(mapIssue(item));
            }
        }
    }

    private IssueSnapshot mapIssue(JsonNode node) {
        int number = node.get("number").asInt();
        String title = node.path("title").asText("");
        String body = node.path("body").asText("");
        boolean open = "open".equalsIgnoreCase(node.path("state").asText(""));
        Set<String> labels = parseLabels(node.path("labels"));
        Instant updatedAt = Instant.parse(node.path("updated_at").asText());
        return new IssueSnapshot(number, title, body, open, labels, updatedAt);
    }

    private Set<String> parseLabels(JsonNode labelsNode) {
        Set<String> labels = new LinkedHashSet<>();
        if (labelsNode.isArray()) {
            for (JsonNode l : labelsNode) {
                String name = l.isTextual() ? l.asText() : l.path("name").asText("");
                if (!name.isBlank()) {
                    labels.add(name);
                }
            }
        }
        return labels;
    }

    @Override
    public Optional<IssueSnapshot> issue(int number) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri("/repos/" + repoSlug() + "/issues/" + number)).GET();
        CachedEntry<IssueSnapshot> cached = issueEtagCache.get(number);
        if (cached != null && cached.etag() != null && !cached.etag().isBlank()) {
            builder.header("If-None-Match", cached.etag());
        }
        ApiResponse resp = send(builder);
        if (resp.statusCode() == 304 && cached != null) {
            return Optional.of(cached.value());
        }
        if (resp.statusCode() == 404) {
            issueEtagCache.remove(number);
            return Optional.empty();
        }
        if (resp.statusCode() != 200) {
            throw new RuntimeException("unexpected status getting issue #" + number + ": " + resp.statusCode());
        }
        IssueSnapshot snapshot = mapIssue(parseJson(resp.body()));
        Optional<String> etag = resp.headers().firstValue("ETag");
        if (etag.isPresent() && !etag.get().isBlank()) {
            issueEtagCache.put(number, new CachedEntry<>(etag.get(), snapshot));
        } else {
            issueEtagCache.remove(number);
        }
        return Optional.of(snapshot);
    }

    @Override
    public Optional<IssueSnapshot> findIssueByMarker(Markers.Marker marker) {
        // Search issues with label=backport, oldest first
        String path = "/repos/" + repoSlug() + "/issues?labels=backport&state=all&sort=created&direction=asc&per_page=100";
        ApiResponse resp = send(HttpRequest.newBuilder(uri(path)).GET());
        if (resp.statusCode() != 200) {
            return Optional.empty();
        }
        List<IssueSnapshot> list = new ArrayList<>();
        collectIssues(resp.body(), list);
        for (IssueSnapshot snap : list) {
            if (snap.marker().filter(marker::equals).isPresent()) {
                return Optional.of(snap);
            }
        }
        Optional<String> nextUri = extractNextLink(resp.headers());
        while (nextUri.isPresent()) {
            ApiResponse page = send(HttpRequest.newBuilder(URI.create(nextUri.get())).GET());
            if (page.statusCode() == 200) {
                List<IssueSnapshot> pageList = new ArrayList<>();
                collectIssues(page.body(), pageList);
                for (IssueSnapshot snap : pageList) {
                    if (snap.marker().filter(marker::equals).isPresent()) {
                        return Optional.of(snap);
                    }
                }
                nextUri = extractNextLink(page.headers());
            } else {
                break;
            }
        }
        return Optional.empty();
    }

    @Override
    public Optional<IssueSnapshot> findIssueByTitle(String title) {
        String path = "/repos/" + repoSlug() + "/issues?state=all&sort=created&direction=desc&per_page=100";
        ApiResponse resp = send(HttpRequest.newBuilder(uri(path)).GET());
        if (resp.statusCode() != 200) {
            return Optional.empty();
        }
        List<IssueSnapshot> list = new ArrayList<>();
        collectIssues(resp.body(), list);
        for (IssueSnapshot snap : list) {
            if (title.equals(snap.title())) {
                return Optional.of(snap);
            }
        }
        Optional<String> nextUri = extractNextLink(resp.headers());
        while (nextUri.isPresent()) {
            ApiResponse page = send(HttpRequest.newBuilder(URI.create(nextUri.get())).GET());
            if (page.statusCode() == 200) {
                List<IssueSnapshot> pageList = new ArrayList<>();
                collectIssues(page.body(), pageList);
                for (IssueSnapshot snap : pageList) {
                    if (title.equals(snap.title())) {
                        return Optional.of(snap);
                    }
                }
                nextUri = extractNextLink(page.headers());
            } else {
                break;
            }
        }
        return Optional.empty();
    }

    @Override
    public Conditional<List<PullSnapshot>> openBackportPulls(Optional<String> etag) {
        String path = "/repos/" + repoSlug() + "/pulls?state=open&per_page=100";
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path)).GET();
        etag.ifPresent(tag -> builder.header("If-None-Match", tag));

        ApiResponse first = send(builder);
        if (first.statusCode() == 304) {
            return new Conditional<>(Optional.empty(), etag);
        }
        if (first.statusCode() != 200) {
            throw new RuntimeException("unexpected status listing pulls: " + first.statusCode());
        }

        Optional<String> newEtag = first.headers().firstValue("ETag");
        List<PullSnapshot> result = new ArrayList<>();
        collectPulls(first.body(), result, true);

        Optional<String> nextUri = extractNextLink(first.headers());
        while (nextUri.isPresent()) {
            ApiResponse page = send(HttpRequest.newBuilder(URI.create(nextUri.get())).GET());
            if (page.statusCode() == 200) {
                collectPulls(page.body(), result, true);
                nextUri = extractNextLink(page.headers());
            } else {
                break;
            }
        }

        return new Conditional<>(Optional.of(result), newEtag);
    }

    private void collectPulls(String body, List<PullSnapshot> target, boolean backportOnly) {
        JsonNode node = parseJson(body);
        if (node.isArray()) {
            for (JsonNode item : node) {
                PullSnapshot snap = mapPull(item);
                if (!backportOnly || snap.headRef().startsWith(RefAllowlist.BACKPORT_PREFIX)) {
                    target.add(snap);
                }
            }
        }
    }

    private PullSnapshot mapPull(JsonNode node) {
        int number = node.get("number").asInt();
        String title = node.path("title").asText("");
        String body = node.path("body").asText("");
        String headRef = node.path("head").path("ref").asText("");
        String headSha = node.path("head").path("sha").asText("");
        String baseRef = node.path("base").path("ref").asText("");
        boolean open = "open".equalsIgnoreCase(node.path("state").asText(""));
        boolean merged = node.hasNonNull("merged_at") || node.path("merged").asBoolean(false);
        Optional<String> mergeCommitSha = node.hasNonNull("merge_commit_sha")
                ? Optional.of(node.path("merge_commit_sha").asText())
                : Optional.empty();
        Set<String> labels = parseLabels(node.path("labels"));
        Instant updatedAt = Instant.parse(node.path("updated_at").asText());
        return new PullSnapshot(number, title, body, headRef, headSha, baseRef, open, merged, mergeCommitSha, labels, updatedAt);
    }

    @Override
    public Optional<PullSnapshot> pull(int number) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri("/repos/" + repoSlug() + "/pulls/" + number)).GET();
        CachedEntry<PullSnapshot> cached = pullEtagCache.get(number);
        if (cached != null && cached.etag() != null && !cached.etag().isBlank()) {
            builder.header("If-None-Match", cached.etag());
        }
        ApiResponse resp = send(builder);
        if (resp.statusCode() == 304 && cached != null) {
            return Optional.of(cached.value());
        }
        if (resp.statusCode() == 404) {
            pullEtagCache.remove(number);
            return Optional.empty();
        }
        if (resp.statusCode() != 200) {
            throw new RuntimeException("unexpected status getting pull #" + number + ": " + resp.statusCode());
        }
        PullSnapshot snapshot = mapPull(parseJson(resp.body()));
        Optional<String> etag = resp.headers().firstValue("ETag");
        if (etag.isPresent() && !etag.get().isBlank()) {
            pullEtagCache.put(number, new CachedEntry<>(etag.get(), snapshot));
        } else {
            pullEtagCache.remove(number);
        }
        return Optional.of(snapshot);
    }

    @Override
    public Optional<PullSnapshot> findPullByHead(String branch) {
        String owner = repoSlug().split("/")[0];
        String path = "/repos/" + repoSlug() + "/pulls?state=all&head="
                + URLEncoder.encode(owner + ":" + branch, StandardCharsets.UTF_8)
                + "&sort=created&direction=desc&per_page=10";
        ApiResponse resp = send(HttpRequest.newBuilder(uri(path)).GET());
        if (resp.statusCode() != 200) {
            return Optional.empty();
        }
        List<PullSnapshot> list = new ArrayList<>();
        collectPulls(resp.body(), list, false);
        for (PullSnapshot pr : list) {
            if (branch.equals(pr.headRef())) {
                return Optional.of(pr);
            }
        }
        return Optional.empty();
    }

    @Override
    public List<ReviewSnapshot> reviews(int prNumber) {
        String path = "/repos/" + repoSlug() + "/pulls/" + prNumber + "/reviews?per_page=100";
        ApiResponse resp = send(HttpRequest.newBuilder(uri(path)).GET());
        if (resp.statusCode() != 200) {
            return List.of();
        }
        List<ReviewSnapshot> list = new ArrayList<>();
        collectReviews(resp.body(), list);

        Optional<String> nextUri = extractNextLink(resp.headers());
        while (nextUri.isPresent()) {
            ApiResponse page = send(HttpRequest.newBuilder(URI.create(nextUri.get())).GET());
            if (page.statusCode() == 200) {
                collectReviews(page.body(), list);
                nextUri = extractNextLink(page.headers());
            } else {
                break;
            }
        }
        return List.copyOf(list);
    }

    private void collectReviews(String body, List<ReviewSnapshot> target) {
        JsonNode node = parseJson(body);
        if (node.isArray()) {
            for (JsonNode item : node) {
                long id = item.get("id").asLong();
                String authorLogin = item.path("user").path("login").asText("");
                String commitSha = item.path("commit_id").asText("");
                String bodyText = item.path("body").asText("");
                target.add(new ReviewSnapshot(id, authorLogin, commitSha, bodyText));
            }
        }
    }

    @Override
    public Conditional<List<WorkflowRun>> workflowRuns(String headSha, Optional<String> etag) {
        String path = "/repos/" + repoSlug() + "/actions/runs?head_sha=" + headSha + "&event=push";
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path)).GET();
        etag.ifPresent(tag -> builder.header("If-None-Match", tag));

        ApiResponse resp = send(builder);
        if (resp.statusCode() == 304) {
            return new Conditional<>(Optional.empty(), etag);
        }
        if (resp.statusCode() != 200) {
            throw new RuntimeException("unexpected status getting workflow runs: " + resp.statusCode());
        }

        Optional<String> newEtag = resp.headers().firstValue("ETag");
        JsonNode root = parseJson(resp.body());
        JsonNode runsNode = root.path("workflow_runs");
        List<WorkflowRun> list = new ArrayList<>();
        if (runsNode.isArray()) {
            for (JsonNode item : runsNode) {
                long runId = item.get("id").asLong();
                String name = item.path("name").asText("");
                String sha = item.path("head_sha").asText("");
                String headBranch = item.path("head_branch").asText("");
                String status = item.path("status").asText("");
                Optional<String> conclusion = item.hasNonNull("conclusion")
                        ? Optional.of(item.path("conclusion").asText())
                        : Optional.empty();
                Instant createdAt = Instant.parse(item.path("created_at").asText());
                list.add(new WorkflowRun(runId, name, sha, headBranch, status, conclusion, createdAt));
            }
        }
        return new Conditional<>(Optional.of(list), newEtag);
    }

    @Override
    public List<WorkflowJob> workflowJobs(long runId) {
        String path = "/repos/" + repoSlug() + "/actions/runs/" + runId + "/jobs?per_page=100";
        ApiResponse resp = send(HttpRequest.newBuilder(uri(path)).GET());
        if (resp.statusCode() != 200) {
            return List.of();
        }
        JsonNode root = parseJson(resp.body());
        JsonNode jobsNode = root.path("jobs");
        List<WorkflowJob> list = new ArrayList<>();
        if (jobsNode.isArray()) {
            for (JsonNode item : jobsNode) {
                long jobId = item.get("id").asLong();
                String name = item.path("name").asText("");
                String status = item.path("status").asText("");
                Optional<String> conclusion = item.hasNonNull("conclusion")
                        ? Optional.of(item.path("conclusion").asText())
                        : Optional.empty();
                list.add(new WorkflowJob(jobId, name, status, conclusion));
            }
        }
        return List.copyOf(list);
    }

    @Override
    public String jobLog(long jobId, int maxBytes) {
        String path = "/repos/" + repoSlug() + "/actions/jobs/" + jobId + "/logs";
        ApiResponse resp = send(HttpRequest.newBuilder(uri(path)).GET());
        if (resp.statusCode() != 200) {
            return "";
        }
        String body = resp.body();
        if (body == null) {
            return "";
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return body;
        }
        return new String(bytes, 0, maxBytes, StandardCharsets.UTF_8);
    }

    @Override
    public String jobLogFull(long jobId) {
        String path = "/repos/" + repoSlug() + "/actions/jobs/" + jobId + "/logs";
        ApiResponse resp = send(HttpRequest.newBuilder(uri(path)).GET());
        if (resp.statusCode() == 404 || resp.statusCode() == 410) {
            return "";
        }
        if (resp.statusCode() != 200) {
            throw new GitHubUnavailableException("unexpected status getting a job log: " + resp.statusCode(), null);
        }
        String body = resp.body();
        return body == null ? "" : body;
    }

    @Override
    public String jobLogTail(long jobId, int maxBytes) {
        String body = jobLogFull(jobId);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return body;
        }
        int start = bytes.length - maxBytes;
        while (start < bytes.length && (bytes[start] & 0xC0) == 0x80) {
            start++; // inside a multi-byte character: drop its tail
        }
        return new String(bytes, start, bytes.length - start, StandardCharsets.UTF_8);
    }

    @Override
    public List<WorkflowRun> completedWorkflowRuns(int limit) {
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be 1 to 100");
        }
        String path = "/repos/" + repoSlug() + "/actions/workflows/"
                + URLEncoder.encode(config.ci().workflow(), StandardCharsets.UTF_8)
                + "/runs?status=completed&event=push&per_page=" + limit;
        ApiResponse resp = send(HttpRequest.newBuilder(uri(path)).GET());
        if (resp.statusCode() != 200) {
            throw new GitHubUnavailableException("unexpected status listing completed runs: " + resp.statusCode(), null);
        }
        JsonNode runsNode = parseJson(resp.body()).path("workflow_runs");
        List<WorkflowRun> list = new ArrayList<>();
        if (runsNode.isArray()) {
            for (JsonNode item : runsNode) {
                Optional<String> conclusion = item.hasNonNull("conclusion")
                        ? Optional.of(item.path("conclusion").asText())
                        : Optional.empty();
                list.add(new WorkflowRun(
                        item.get("id").asLong(),
                        item.path("name").asText(""),
                        item.path("head_sha").asText(""),
                        item.path("head_branch").asText(""),
                        item.path("status").asText(""),
                        conclusion,
                        Instant.parse(item.path("created_at").asText())));
            }
        }
        return List.copyOf(list);
    }

    @Override
    public Optional<Comparison> compare(String base, String head) {
        if (!COMMIT_PATTERN.matcher(base).matches() || !COMMIT_PATTERN.matcher(head).matches()) {
            throw new IllegalArgumentException("not a commit id");
        }
        String path = "/repos/" + repoSlug() + "/compare/" + base + "..." + head + "?per_page=1";
        ApiResponse resp = send(HttpRequest.newBuilder(uri(path)).GET());
        if (resp.statusCode() == 404) {
            return Optional.empty();
        }
        if (resp.statusCode() != 200) {
            throw new GitHubUnavailableException("unexpected status comparing commits: " + resp.statusCode(), null);
        }
        JsonNode root = parseJson(resp.body());
        String mergeBase = root.path("merge_base_commit").path("sha").asText("");
        return Optional.of(new Comparison(
                root.path("status").asText(""), mergeBase.isBlank() ? Optional.empty() : Optional.of(mergeBase)));
    }

    @Override
    public Optional<String> remoteBranch(String name) {
        String path = "/repos/" + repoSlug() + "/git/ref/heads/" + name;
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path)).GET();
        CachedEntry<String> cached = remoteBranchEtagCache.get(name);
        if (cached != null && cached.etag() != null && !cached.etag().isBlank()) {
            builder.header("If-None-Match", cached.etag());
        }
        ApiResponse resp = send(builder);
        if (resp.statusCode() == 304 && cached != null) {
            return Optional.of(cached.value());
        }
        if (resp.statusCode() == 404) {
            remoteBranchEtagCache.remove(name);
            return Optional.empty();
        }
        if (resp.statusCode() != 200) {
            return Optional.empty();
        }
        JsonNode node = parseJson(resp.body());
        String sha = node.path("object").path("sha").asText();
        if (sha.isBlank()) {
            remoteBranchEtagCache.remove(name);
            return Optional.empty();
        }
        Optional<String> etag = resp.headers().firstValue("ETag");
        if (etag.isPresent() && !etag.get().isBlank()) {
            remoteBranchEtagCache.put(name, new CachedEntry<>(etag.get(), sha));
        } else {
            remoteBranchEtagCache.remove(name);
        }
        return Optional.of(sha);
    }

    @Override
    public Map<String, String> remoteBranches(String prefix) {
        String path = "/repos/" + repoSlug() + "/git/matching-refs/heads/" + prefix;
        ApiResponse resp = send(HttpRequest.newBuilder(uri(path)).GET());
        if (resp.statusCode() != 200) {
            return Map.of();
        }
        JsonNode node = parseJson(resp.body());
        Map<String, String> result = new LinkedHashMap<>();
        if (node.isArray()) {
            for (JsonNode item : node) {
                String ref = item.path("ref").asText();
                String sha = item.path("object").path("sha").asText();
                if (ref.startsWith("refs/heads/")) {
                    String branch = ref.substring("refs/heads/".length());
                    result.put(branch, sha);
                }
            }
        }
        return Collections.unmodifiableMap(result);
    }

    @Override
    public Optional<String> remoteTag(String name) {
        String path = "/repos/" + repoSlug() + "/git/ref/tags/" + name;
        ApiResponse resp = send(HttpRequest.newBuilder(uri(path)).GET());
        if (resp.statusCode() == 404) {
            return Optional.empty();
        }
        if (resp.statusCode() != 200) {
            return Optional.empty();
        }
        JsonNode node = parseJson(resp.body());
        String type = node.path("object").path("type").asText();
        String sha = node.path("object").path("sha").asText();
        if ("tag".equals(type)) {
            // Annotated tag: peel to get the commit SHA
            ApiResponse tagResp = send(HttpRequest.newBuilder(uri("/repos/" + repoSlug() + "/git/tags/" + sha)).GET());
            if (tagResp.statusCode() == 200) {
                JsonNode tagNode = parseJson(tagResp.body());
                String commitSha = tagNode.path("object").path("sha").asText();
                return commitSha.isBlank() ? Optional.empty() : Optional.of(commitSha);
            }
        }
        return sha.isBlank() ? Optional.empty() : Optional.of(sha);
    }

    @Override
    public String authenticatedLogin() {
        if (credentials.kind() == GitHubCredentials.Kind.APP) {
            // GET /user does not work with an installation token: the identity is the App's bot account
            return credentials.botLogin().orElseThrow(() -> new IllegalStateException("no bot login for the App"));
        }
        ApiResponse resp = send(HttpRequest.newBuilder(uri("/user")).GET());
        if (resp.statusCode() != 200) {
            throw new RuntimeException("failed to get authenticated user: " + resp.statusCode());
        }
        return parseJson(resp.body()).path("login").asText();
    }

    @Override
    public RateLimit rateLimit() {
        ApiResponse resp = send(HttpRequest.newBuilder(uri("/rate_limit")).GET());
        if (resp.statusCode() != 200) {
            throw new RuntimeException("failed to get rate limit: " + resp.statusCode());
        }
        JsonNode node = parseJson(resp.body()).path("rate");
        int limit = node.path("limit").asInt(5000);
        int remaining = node.path("remaining").asInt(5000);
        long reset = node.path("reset").asLong(clock.instant().getEpochSecond() + 3600);
        return new RateLimit(limit, remaining, Instant.ofEpochSecond(reset));
    }

    @Override
    public Set<String> labels() {
        String path = "/repos/" + repoSlug() + "/labels?per_page=100";
        ApiResponse resp = send(HttpRequest.newBuilder(uri(path)).GET());
        if (resp.statusCode() != 200) {
            return Set.of();
        }
        Set<String> set = new LinkedHashSet<>();
        collectLabelNames(resp.body(), set);

        Optional<String> nextUri = extractNextLink(resp.headers());
        while (nextUri.isPresent()) {
            ApiResponse page = send(HttpRequest.newBuilder(URI.create(nextUri.get())).GET());
            if (page.statusCode() == 200) {
                collectLabelNames(page.body(), set);
                nextUri = extractNextLink(page.headers());
            } else {
                break;
            }
        }
        return Collections.unmodifiableSet(set);
    }

    private void collectLabelNames(String body, Set<String> target) {
        JsonNode node = parseJson(body);
        if (node.isArray()) {
            for (JsonNode item : node) {
                String name = item.path("name").asText("");
                if (!name.isBlank()) {
                    target.add(name);
                }
            }
        }
    }

    @Override
    public Optional<String> tokenScopes() {
        if (credentials.kind() == GitHubCredentials.Kind.APP) {
            return Optional.empty(); // installation tokens carry no scopes: see installationPermissions()
        }
        ApiResponse resp = send(HttpRequest.newBuilder(uri("/user")).GET());
        return resp.headers().firstValue("X-OAuth-Scopes").filter(s -> !s.isBlank());
    }

    @Override
    public Optional<Map<String, String>> installationPermissions() {
        return credentials.installation().map(GitHubCredentials.Installation::permissions);
    }

    @Override
    public Optional<String> installationRepositorySelection() {
        return credentials.installation().map(GitHubCredentials.Installation::repositorySelection);
    }

    @Override
    public Instant serverTime() {
        ApiResponse resp = send(HttpRequest.newBuilder(uri("/rate_limit")).GET());
        Optional<String> dateHeader = resp.headers().firstValue("Date");
        if (dateHeader.isPresent()) {
            try {
                return DateTimeFormatter.RFC_1123_DATE_TIME.parse(dateHeader.get(), Instant::from);
            } catch (DateTimeParseException e) {
                throw new RuntimeException("invalid Date header: " + dateHeader.get(), e);
            }
        }
        throw new RuntimeException("missing Date header in GitHub response");
    }

    // ---- Ledger Writes (Allowed in Stage Mode)

    @Override
    public Created<IssueSnapshot> ensureIssue(
            OpContext ctx, Markers.Marker marker, String title, String body, Set<String> labels) {
        Optional<IssueSnapshot> existing = findIssueByMarker(marker);
        if (existing.isPresent()) {
            return new Created<>(existing.get(), false);
        }

        String renderedMarker = Markers.render(marker);
        String fullBody = (body == null || body.isBlank())
                ? renderedMarker
                : (body.contains(renderedMarker) ? body : (body + "\n\n" + renderedMarker));

        Intent intent = Intent.begin(store, "ensure_issue", renderedMarker, ctx.bugId(), ctx.jobId());
        pace();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("title", title);
        payload.put("body", fullBody);
        payload.put("labels", List.copyOf(labels));

        ApiResponse resp;
        try {
            resp = send(HttpRequest.newBuilder(uri("/repos/" + repoSlug() + "/issues"))
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload), StandardCharsets.UTF_8)));
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }

        if (resp.statusCode() != 201) {
            throw new RuntimeException("failed to create issue: HTTP " + resp.statusCode() + " - " + resp.body());
        }

        IssueSnapshot created = mapIssue(parseJson(resp.body()));
        intent.done("created");
        return new Created<>(created, true);
    }

    @Override
    public Created<IssueSnapshot> ensureIssueByTitle(OpContext ctx, String title, String body, Set<String> labels) {
        Optional<IssueSnapshot> existing = findIssueByTitle(title);
        if (existing.isPresent()) {
            return new Created<>(existing.get(), false);
        }

        Intent intent = Intent.begin(store, "ensure_issue", title, ctx.bugId(), ctx.jobId());
        pace();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("title", title);
        payload.put("body", body != null ? body : "");
        payload.put("labels", List.copyOf(labels));

        ApiResponse resp;
        try {
            resp = send(HttpRequest.newBuilder(uri("/repos/" + repoSlug() + "/issues"))
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload), StandardCharsets.UTF_8)));
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }

        if (resp.statusCode() != 201) {
            throw new RuntimeException("failed to create issue by title: HTTP " + resp.statusCode() + " - " + resp.body());
        }

        IssueSnapshot created = mapIssue(parseJson(resp.body()));
        intent.done("created");
        return new Created<>(created, true);
    }

    @Override
    public IssueSnapshot updateIssue(OpContext ctx, int number, IssueUpdate update) {
        Intent intent = Intent.begin(store, "update_issue", String.valueOf(number), ctx.bugId(), ctx.jobId());

        Map<String, Object> payload = new LinkedHashMap<>();
        update.title().ifPresent(t -> payload.put("title", t));

        if (update.body().isPresent()) {
            String newBody = update.body().get();
            // If new body has no marker, preserve existing issue marker
            if (Markers.find(newBody).isEmpty()) {
                Optional<IssueSnapshot> current = issue(number);
                if (current.isPresent() && current.get().marker().isPresent()) {
                    newBody = newBody + "\n\n" + Markers.render(current.get().marker().get());
                }
            }
            payload.put("body", newBody);
        }

        update.state().ifPresent(s -> payload.put("state", s.name().toLowerCase()));
        update.reason().ifPresent(r -> payload.put("state_reason", r.name().toLowerCase()));

        ApiResponse resp;
        try {
            resp = send(HttpRequest.newBuilder(uri("/repos/" + repoSlug() + "/issues/" + number))
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload), StandardCharsets.UTF_8)));
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }

        if (resp.statusCode() != 200) {
            throw new RuntimeException("failed to update issue #" + number + ": HTTP " + resp.statusCode() + " - " + resp.body());
        }

        IssueSnapshot updated = mapIssue(parseJson(resp.body()));
        intent.done("updated");
        return updated;
    }

    @Override
    public Created<Long> ensureComment(OpContext ctx, int number, String dedupeKey, String body) {
        String dedupeMarker = "<!-- jchaos:comment " + dedupeKey + " -->";

        // Check if comment with dedupeKey already exists
        String path = "/repos/" + repoSlug() + "/issues/" + number + "/comments?per_page=100";
        ApiResponse listResp = send(HttpRequest.newBuilder(uri(path)).GET());
        if (listResp.statusCode() == 200) {
            JsonNode comments = parseJson(listResp.body());
            if (comments.isArray()) {
                for (JsonNode c : comments) {
                    String commentBody = c.path("body").asText("");
                    if (commentBody.contains(dedupeMarker)) {
                        return new Created<>(c.get("id").asLong(), false);
                    }
                }
            }
        }

        Intent intent = Intent.begin(store, "ensure_comment", number + ":" + dedupeKey, ctx.bugId(), ctx.jobId());
        String fullBody = (body == null || body.isBlank())
                ? dedupeMarker
                : (body.contains(dedupeMarker) ? body : (body + "\n\n" + dedupeMarker));

        pace();

        Map<String, Object> payload = Map.of("body", fullBody);
        ApiResponse resp;
        try {
            resp = send(HttpRequest.newBuilder(uri("/repos/" + repoSlug() + "/issues/" + number + "/comments"))
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload), StandardCharsets.UTF_8)));
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }

        if (resp.statusCode() != 201) {
            throw new RuntimeException("failed to post comment on #" + number + ": HTTP " + resp.statusCode() + " - " + resp.body());
        }

        long commentId = parseJson(resp.body()).get("id").asLong();
        intent.done("created");
        return new Created<>(commentId, true);
    }

    @Override
    public void setIssueLabels(OpContext ctx, int number, Set<String> labels) {
        Labels.requireSystemOwned(labels);

        Optional<IssueSnapshot> existing = issue(number);
        Set<String> currentLabels = existing.map(IssueSnapshot::labels).orElse(Set.of());

        Set<String> target = new LinkedHashSet<>();
        for (String label : currentLabels) {
            if (!Labels.isSystemOwned(label)) {
                target.add(label);
            }
        }
        target.addAll(labels);

        if (currentLabels.equals(target)) {
            return;
        }

        putIssueLabels(ctx, "set_issue_labels", String.valueOf(number), number, target);
    }

    @Override
    public void setControlPaused(OpContext ctx, int number, boolean paused) {
        Set<String> currentLabels = issue(number).map(IssueSnapshot::labels).orElse(Set.of());
        Set<String> target = new LinkedHashSet<>(currentLabels);
        if (paused) {
            target.add(Labels.JCHAOS_PAUSED);
        } else {
            target.remove(Labels.JCHAOS_PAUSED);
        }

        if (currentLabels.equals(target)) {
            return;
        }

        putIssueLabels(ctx, "set_control_paused", number + ":" + paused, number, target);
    }

    private void putIssueLabels(OpContext ctx, String action, String intentTarget, int number, Set<String> target) {
        Intent intent = Intent.begin(store, action, intentTarget, ctx.bugId(), ctx.jobId());

        Map<String, Object> payload = Map.of("labels", List.copyOf(target));
        ApiResponse resp;
        try {
            resp = send(HttpRequest.newBuilder(uri("/repos/" + repoSlug() + "/issues/" + number + "/labels"))
                    .PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload), StandardCharsets.UTF_8)));
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }

        if (resp.statusCode() != 200) {
            throw new RuntimeException("failed to set labels on issue #" + number + ": HTTP " + resp.statusCode());
        }
        issueEtagCache.remove(number);
        intent.done("updated");
    }

    @Override
    public Created<String> ensureLabel(OpContext ctx, String name) {
        Intent intent = Intent.begin(store, "ensure_label", name, ctx.bugId(), ctx.jobId());

        Map<String, Object> payload = Map.of("name", name, "color", "ededed");
        ApiResponse resp;
        try {
            resp = send(HttpRequest.newBuilder(uri("/repos/" + repoSlug() + "/labels"))
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload), StandardCharsets.UTF_8)));
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }

        if (resp.statusCode() == 201) {
            intent.done("created");
            return new Created<>(name, true);
        }
        if (resp.statusCode() == 422) {
            // Already exists
            intent.done("already_present");
            return new Created<>(name, false);
        }

        throw new RuntimeException("failed to ensure label " + name + ": HTTP " + resp.statusCode());
    }

    // ---- Code Writes (Refused in Stage Mode)

    @Override
    public PushResult pushBranch(OpContext ctx, String branch, String sha, boolean allowFastForward) {
        refAllowlist.requirePushBranchAllowed(branch, allowFastForward);
        refuseIfStageMode(GatewayOperation.PUSH_BRANCH, ctx, branch);

        Optional<String> remote = remoteBranch(branch);
        if (remote.isPresent()) {
            if (remote.get().equals(sha)) {
                return PushResult.ALREADY_PRESENT;
            }
            if (!allowFastForward) {
                return PushResult.REMOTE_DIFFERS;
            }
        }

        Intent intent = Intent.begin(store, "push_branch", branch + ":" + sha, ctx.bugId(), ctx.jobId());

        jchaos.git.GitCommand push = jchaos.git.GitCommand.forMirror(config.home())
                .allowing(jchaos.git.GitCommand.Protocol.HTTPS, jchaos.git.GitCommand.Protocol.FILE);
        if (token() != null && !token().isBlank()) {
            push = push.withOriginToken(token());
        }

        String refspec = sha + ":refs/heads/" + branch;
        final jchaos.git.GitCommand finalPush = push;
        jchaos.git.ProcessResult result = lock.with(() -> runner.run(finalPush.spec("push", "--porcelain", "origin", refspec)));

        if (result.success()) {
            remoteBranchEtagCache.remove(branch);
            intent.done("pushed");
            return PushResult.PUSHED;
        }

        String output = result.stdout() + "\n" + result.stderr();
        if (output.contains("[rejected") || output.contains("non-fast-forward") || output.contains("fetch first") || output.contains("already exists")) {
            intent.done("remote_differs");
            return PushResult.REMOTE_DIFFERS;
        }

        throw new GitHubUnavailableException("git push failed: " + redactor.redact(output), null);
    }

    @Override
    public PushResult pushTag(OpContext ctx, String name) {
        refAllowlist.requirePushTagAllowed(name);
        refuseIfStageMode(GatewayOperation.PUSH_TAG, ctx, name);

        Optional<String> remote = remoteTag(name);
        if (remote.isPresent()) {
            jchaos.git.GitReader reader = new jchaos.git.GitReader(runner, jchaos.git.GitCommand.forMirror(config.home()));
            Optional<String> local = reader.resolve("refs/tags/" + name);
            if (local.isPresent() && local.get().equals(remote.get())) {
                return PushResult.ALREADY_PRESENT;
            }
            return PushResult.REMOTE_DIFFERS;
        }

        Intent intent = Intent.begin(store, "push_tag", name, ctx.bugId(), ctx.jobId());

        jchaos.git.GitCommand push = jchaos.git.GitCommand.forMirror(config.home())
                .allowing(jchaos.git.GitCommand.Protocol.HTTPS, jchaos.git.GitCommand.Protocol.FILE);
        if (token() != null && !token().isBlank()) {
            push = push.withOriginToken(token());
        }

        String refspec = "refs/tags/" + name + ":refs/tags/" + name;
        final jchaos.git.GitCommand finalPush = push;
        jchaos.git.ProcessResult result = lock.with(() -> runner.run(finalPush.spec("push", "--porcelain", "origin", refspec)));

        if (result.success()) {
            intent.done("pushed");
            return PushResult.PUSHED;
        }

        String output = result.stdout() + "\n" + result.stderr();
        if (output.contains("[rejected") || output.contains("already exists")) {
            intent.done("remote_differs");
            return PushResult.REMOTE_DIFFERS;
        }

        throw new GitHubUnavailableException("git push tag failed: " + redactor.redact(output), null);
    }

    @Override
    public void deleteBranch(OpContext ctx, String branch) {
        refAllowlist.requireDeleteBranchAllowed(branch);
        refuseIfStageMode(GatewayOperation.DELETE_BRANCH, ctx, branch);

        Intent intent = Intent.begin(store, "delete_branch", branch, ctx.bugId(), ctx.jobId());

        String path = "/repos/" + repoSlug() + "/git/refs/heads/" + branch;
        ApiResponse resp = send(HttpRequest.newBuilder(uri(path)).DELETE());
        if (resp.statusCode() == 204 || resp.statusCode() == 404 || resp.statusCode() == 422) {
            remoteBranchEtagCache.remove(branch);
            intent.done("deleted");
            return;
        }

        throw new RuntimeException("failed to delete branch " + branch + ": HTTP " + resp.statusCode());
    }

    @Override
    public Created<PullSnapshot> ensurePull(
            OpContext ctx, Markers.Marker marker, String head, String title, String body) {
        refuseIfStageMode(GatewayOperation.ENSURE_PULL, ctx, head);

        Optional<PullSnapshot> existing = findPullByHead(head);
        if (existing.isPresent()) {
            return new Created<>(existing.get(), false);
        }

        String renderedMarker = Markers.render(marker);
        String fullBody = (body == null || body.isBlank())
                ? renderedMarker
                : (body.contains(renderedMarker) ? body : (body + "\n\n" + renderedMarker));

        Intent intent = Intent.begin(store, "ensure_pull", head, ctx.bugId(), ctx.jobId());
        pace();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("title", title);
        payload.put("body", fullBody);
        payload.put("head", head);
        payload.put("base", config.repo().baseBranch());

        ApiResponse resp;
        try {
            resp = send(HttpRequest.newBuilder(uri("/repos/" + repoSlug() + "/pulls"))
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload), StandardCharsets.UTF_8)));
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }

        if (resp.statusCode() == 201) {
            PullSnapshot created = mapPull(parseJson(resp.body()));
            intent.done("created");
            return new Created<>(created, true);
        }

        if (resp.statusCode() == 422) {
            Optional<PullSnapshot> recheck = findPullByHead(head);
            if (recheck.isPresent()) {
                intent.done("already_present");
                return new Created<>(recheck.get(), false);
            }
        }

        throw new RuntimeException("failed to create pull request for " + head + ": HTTP " + resp.statusCode() + " - " + resp.body());
    }

    @Override
    public PullSnapshot updatePull(OpContext ctx, int number, Optional<String> title, Optional<String> body) {
        refuseIfStageMode(GatewayOperation.UPDATE_PULL, ctx, String.valueOf(number));

        Intent intent = Intent.begin(store, "update_pull", String.valueOf(number), ctx.bugId(), ctx.jobId());

        Map<String, Object> payload = new LinkedHashMap<>();
        title.ifPresent(t -> payload.put("title", t));
        body.ifPresent(b -> payload.put("body", b));

        ApiResponse resp;
        try {
            resp = send(HttpRequest.newBuilder(uri("/repos/" + repoSlug() + "/pulls/" + number))
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload), StandardCharsets.UTF_8)));
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }

        if (resp.statusCode() != 200) {
            throw new RuntimeException("failed to update pull #" + number + ": HTTP " + resp.statusCode() + " - " + resp.body());
        }

        PullSnapshot updated = mapPull(parseJson(resp.body()));
        pullEtagCache.remove(number);
        intent.done("updated");
        return updated;
    }

    @Override
    public void closePull(OpContext ctx, int number, String reason) {
        refuseIfStageMode(GatewayOperation.CLOSE_PULL, ctx, String.valueOf(number));

        Optional<PullSnapshot> current = pull(number);
        if (current.isPresent() && !current.get().open()) {
            return;
        }

        if (reason != null && !reason.isBlank()) {
            ensureComment(ctx, number, "closure", reason);
        }

        Intent intent = Intent.begin(store, "close_pull", String.valueOf(number), ctx.bugId(), ctx.jobId());

        Map<String, Object> payload = Map.of("state", "closed");
        ApiResponse resp;
        try {
            resp = send(HttpRequest.newBuilder(uri("/repos/" + repoSlug() + "/pulls/" + number))
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload), StandardCharsets.UTF_8)));
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }

        if (resp.statusCode() != 200 && resp.statusCode() != 404) {
            throw new RuntimeException("failed to close pull #" + number + ": HTTP " + resp.statusCode());
        }
        pullEtagCache.remove(number);
        intent.done("closed");
    }

    @Override
    public void setPullLabels(OpContext ctx, int number, Set<String> labels) {
        Labels.requireSystemOwned(labels);
        refuseIfStageMode(GatewayOperation.SET_PULL_LABELS, ctx, String.valueOf(number));

        Optional<PullSnapshot> existing = pull(number);
        Set<String> currentLabels = existing.map(PullSnapshot::labels).orElse(Set.of());

        Set<String> target = new LinkedHashSet<>();
        for (String label : currentLabels) {
            if (!Labels.isSystemOwned(label)) {
                target.add(label);
            }
        }
        target.addAll(labels);

        if (currentLabels.equals(target)) {
            return;
        }

        Intent intent = Intent.begin(store, "set_pull_labels", String.valueOf(number), ctx.bugId(), ctx.jobId());

        Map<String, Object> payload = Map.of("labels", List.copyOf(target));
        ApiResponse resp;
        try {
            resp = send(HttpRequest.newBuilder(uri("/repos/" + repoSlug() + "/issues/" + number + "/labels"))
                    .PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload), StandardCharsets.UTF_8)));
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }

        if (resp.statusCode() != 200) {
            throw new RuntimeException("failed to set labels on pull #" + number + ": HTTP " + resp.statusCode());
        }
        pullEtagCache.remove(number);
        intent.done("updated");
    }

    @Override
    public Created<ReviewSnapshot> postReview(
            OpContext ctx, int prNumber, String headSha, ReviewEvent event, String body) {
        refuseIfStageMode(GatewayOperation.POST_REVIEW, ctx, String.valueOf(prNumber));

        String myLogin = authenticatedLogin();
        List<ReviewSnapshot> existingReviews = reviews(prNumber);
        for (ReviewSnapshot r : existingReviews) {
            if (r.commitSha().equals(headSha) && (myLogin.isEmpty() || r.authorLogin().equals(myLogin))) {
                return new Created<>(r, false);
            }
        }

        Intent intent = Intent.begin(store, "post_review", prNumber + ":" + headSha, ctx.bugId(), ctx.jobId());
        pace();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("commit_id", headSha);
        payload.put("event", event.name());
        payload.put("body", body != null ? body : "");

        ApiResponse resp;
        try {
            resp = send(HttpRequest.newBuilder(uri("/repos/" + repoSlug() + "/pulls/" + prNumber + "/reviews"))
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload), StandardCharsets.UTF_8)));
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }

        if (resp.statusCode() != 200 && resp.statusCode() != 201) {
            throw new RuntimeException("failed to post review on pull #" + prNumber + ": HTTP " + resp.statusCode() + " - " + resp.body());
        }

        JsonNode node = parseJson(resp.body());
        long id = node.get("id").asLong();
        ReviewSnapshot created = new ReviewSnapshot(id, myLogin, headSha, body != null ? body : "");
        intent.done("created");
        return new Created<>(created, true);
    }

    @Override
    public MergeResult mergePull(
            OpContext ctx, int number, String expectedHeadSha, String commitTitle, String commitMessage) {
        refuseIfStageMode(GatewayOperation.MERGE_PULL, ctx, String.valueOf(number));

        Optional<PullSnapshot> current = pull(number);
        if (current.isEmpty()) {
            return new MergeResult(MergeResult.Status.NOT_MERGEABLE, Optional.empty());
        }
        if (current.get().merged()) {
            return new MergeResult(MergeResult.Status.MERGED, current.get().mergeCommitSha());
        }
        if (!current.get().headSha().equals(expectedHeadSha)) {
            return new MergeResult(MergeResult.Status.HEAD_CHANGED, Optional.empty());
        }

        Intent intent = Intent.begin(store, "merge_pull", number + ":" + expectedHeadSha, ctx.bugId(), ctx.jobId());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sha", expectedHeadSha);
        payload.put("merge_method", "squash");
        if (commitTitle != null && !commitTitle.isBlank()) {
            payload.put("commit_title", commitTitle);
        }
        if (commitMessage != null && !commitMessage.isBlank()) {
            payload.put("commit_message", commitMessage);
        }

        ApiResponse resp;
        try {
            resp = send(HttpRequest.newBuilder(uri("/repos/" + repoSlug() + "/pulls/" + number + "/merge"))
                    .PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload), StandardCharsets.UTF_8)));
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }

        if (resp.statusCode() == 200) {
            JsonNode node = parseJson(resp.body());
            String sha = node.path("sha").asText("");
            pullEtagCache.remove(number);
            intent.done("merged");
            return new MergeResult(MergeResult.Status.MERGED, sha.isBlank() ? Optional.empty() : Optional.of(sha));
        }

        if (resp.statusCode() == 409 || resp.statusCode() == 405) {
            Optional<PullSnapshot> recheck = pull(number);
            if (recheck.isPresent()) {
                if (recheck.get().merged()) {
                    intent.done("merged");
                    return new MergeResult(MergeResult.Status.MERGED, recheck.get().mergeCommitSha());
                }
                if (!recheck.get().headSha().equals(expectedHeadSha)) {
                    return new MergeResult(MergeResult.Status.HEAD_CHANGED, Optional.empty());
                }
            }
            return new MergeResult(MergeResult.Status.NOT_MERGEABLE, Optional.empty());
        }

        throw new RuntimeException("failed to merge pull #" + number + ": HTTP " + resp.statusCode() + " - " + resp.body());
    }

    @Override
    public UpdateBranchResult updateBranch(OpContext ctx, int number, String expectedHeadSha) {
        refuseIfStageMode(GatewayOperation.UPDATE_BRANCH, ctx, String.valueOf(number));

        Optional<PullSnapshot> current = pull(number);
        if (current.isPresent() && !current.get().headSha().equals(expectedHeadSha)) {
            return UpdateBranchResult.HEAD_CHANGED;
        }

        Intent intent = Intent.begin(store, "update_branch", number + ":" + expectedHeadSha, ctx.bugId(), ctx.jobId());

        Map<String, Object> payload = Map.of("expected_head_sha", expectedHeadSha);
        ApiResponse resp;
        try {
            resp = send(HttpRequest.newBuilder(uri("/repos/" + repoSlug() + "/pulls/" + number + "/update-branch"))
                    .PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload), StandardCharsets.UTF_8)));
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }

        if (resp.statusCode() == 202) {
            pullEtagCache.remove(number);
            intent.done("accepted");
            return UpdateBranchResult.ACCEPTED;
        }

        if (resp.statusCode() == 422) {
            JsonNode node = parseJson(resp.body());
            String msg = node.path("message").asText().toLowerCase();
            if (msg.contains("head branch was modified") || msg.contains("expected_head_sha")) {
                return UpdateBranchResult.HEAD_CHANGED;
            }
            return UpdateBranchResult.CONFLICT;
        }

        Optional<PullSnapshot> recheck = pull(number);
        if (recheck.isPresent() && !recheck.get().headSha().equals(expectedHeadSha)) {
            return UpdateBranchResult.HEAD_CHANGED;
        }

        throw new RuntimeException("failed to update branch on pull #" + number + ": HTTP " + resp.statusCode() + " - " + resp.body());
    }

    @Override
    public RerunResult rerunFailedJobs(OpContext ctx, long runId) {
        refuseIfStageMode(GatewayOperation.RERUN_FAILED_JOBS, ctx, String.valueOf(runId));

        Intent intent = Intent.begin(store, "rerun_failed_jobs", String.valueOf(runId), ctx.bugId(), ctx.jobId());

        ApiResponse resp = send(HttpRequest.newBuilder(
                        uri("/repos/" + repoSlug() + "/actions/runs/" + runId + "/rerun-failed-jobs"))
                .POST(HttpRequest.BodyPublishers.noBody()));

        if (resp.statusCode() == 201) {
            intent.done("accepted");
            return RerunResult.ACCEPTED;
        }
        // 403: the run is still in progress (or the token cannot write Actions), 404: the run is gone,
        // 409 and 422: the run cannot be re-run now
        if (resp.statusCode() == 403 || resp.statusCode() == 404 || resp.statusCode() == 409
                || resp.statusCode() == 422) {
            intent.done("refused");
            return RerunResult.NOT_RERUNNABLE;
        }

        throw new RuntimeException("failed to re-run the failed jobs of run " + runId + ": HTTP " + resp.statusCode());
    }
}
