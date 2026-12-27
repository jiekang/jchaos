package jchaos.github;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import jchaos.ops.SecretRedactor;

/**
 * {@link GitHubCredentials} of a GitHub App installed on the repository. A short JWT ({@link JwtSigner}) is exchanged for
 * an installation access token that is narrowed to the one repository and to the permissions the daemon needs. The token
 * lives for an hour: it is cached and replaced when less than five minutes remain, so a git push that starts just before
 * the refresh point still has a valid token for its whole run. One lock makes concurrent callers share a single mint.
 *
 * <p>Neither the JWT, nor the installation token, nor any key bytes are ever logged or put in an exception message.
 * The App's slug and the bot's user id come from the network, so they are validated before they are used.
 */
public final class AppCredentials implements GitHubCredentials {

    /** Remaining lifetime under which the cached token is replaced. */
    static final Duration REFRESH_BEFORE_EXPIRY = Duration.ofMinutes(5);

    /** The permissions of the installation token: what the daemon needs and nothing else. */
    public static final Map<String, String> PERMISSIONS = Map.of(
            "contents", "write",
            "pull_requests", "write",
            "issues", "write",
            "actions", "write",
            "metadata", "read");

    private static final int MAX_RETRIES = DefaultGitHubGateway.DEFAULT_MAX_RETRIES;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final String API_VERSION = "2022-11-28";
    private static final String USER_AGENT = "jchaos-daemon";
    private static final Pattern DIGITS = Pattern.compile("[0-9]+");
    private static final Pattern SLUG = Pattern.compile("[a-z0-9-]+");

    private final JwtSigner signer;
    private final String repoSlug;
    private final Clock clock;
    private final HttpClient httpClient;
    private final String apiBase;
    private final ObjectMapper json = new ObjectMapper();

    private final ReentrantLock tokenLock = new ReentrantLock();
    private final ReentrantLock botLock = new ReentrantLock();
    private volatile String installationId;
    private volatile CachedToken cached;
    private volatile String slug;
    private volatile BotUser botUser;

    private record CachedToken(String token, Instant expiresAt) {}

    private record Response(int status, HttpHeaders headers, String body) {}

    /** A failure that is worth another attempt: a network error or a 5xx answer. */
    private static final class TransientFailure extends Exception {
        private static final long serialVersionUID = 1L;

        TransientFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    @FunctionalInterface
    private interface Attempt<T> {
        T run() throws TransientFailure;
    }

    /**
     * @param clientId       the App's client ID, the JWT issuer
     * @param privateKey     the App's key, see {@link AppPrivateKey#load}
     * @param installationId the installation id, or empty to discover it with {@code GET /repos/{slug}/installation}
     * @param repoSlug       {@code owner/name} of the one repository the token is narrowed to
     * @param apiBaseUri     the GitHub API root (injected so a test can stand in for GitHub)
     */
    public AppCredentials(
            String clientId,
            PrivateKey privateKey,
            Optional<String> installationId,
            String repoSlug,
            Clock clock,
            HttpClient httpClient,
            URI apiBaseUri) {
        this.signer = new JwtSigner(clientId, privateKey, clock);
        this.installationId = installationId.map(AppCredentials::requireDigits).orElse(null);
        this.repoSlug = RefAllowlist.requireValidSlug(repoSlug);
        this.clock = clock;
        this.httpClient = httpClient;
        this.apiBase = apiBaseUri.toString().replaceAll("/+$", "");
    }

    // ---- GitHubCredentials

    @Override
    public String token() {
        return retrying(this::tokenOnce);
    }

    @Override
    public void invalidate() {
        cached = null;
    }

    @Override
    public Kind kind() {
        return Kind.APP;
    }

    @Override
    public Optional<String> botLogin() {
        return Optional.of(retrying(this::slugOnce) + "[bot]");
    }

    @Override
    public Optional<BotUser> botUser() {
        return Optional.of(retrying(this::botUserOnce));
    }

    @Override
    public Optional<Installation> installation() {
        return Optional.of(retrying(this::installationOnce));
    }

    @Override
    public List<String> secretValues() {
        CachedToken current = cached;
        return current == null ? List.of() : List.of(current.token());
    }

    @Override
    public String toString() {
        return "AppCredentials[]";
    }

    // ---- Token

    private String tokenOnce() throws TransientFailure {
        CachedToken current = fresh();
        if (current != null) {
            return current.token();
        }
        tokenLock.lock();
        try {
            current = fresh();
            if (current != null) {
                return current.token();
            }
            String id = installationId();
            Response response = jwtRequest("POST", "/app/installations/" + id + "/access_tokens", mintBody(),
                    "mint an installation token");
            JsonNode body = parse(response.body());
            String token = body.path("token").asText("");
            Instant expiresAt;
            try {
                expiresAt = Instant.parse(body.path("expires_at").asText(""));
            } catch (DateTimeParseException e) {
                throw new GitHubUnavailableException("GitHub returned an installation token without a valid expiry", null);
            }
            if (token.isBlank()) {
                throw new GitHubUnavailableException("GitHub returned no installation token", null);
            }
            cached = new CachedToken(token, expiresAt);
            return token;
        } finally {
            tokenLock.unlock();
        }
    }

    /** The cached token while more than {@link #REFRESH_BEFORE_EXPIRY} remains, else {@code null}. */
    private CachedToken fresh() {
        CachedToken current = cached;
        if (current != null && clock.instant().isBefore(current.expiresAt().minus(REFRESH_BEFORE_EXPIRY))) {
            return current;
        }
        return null;
    }

    private String mintBody() {
        ObjectNode root = json.createObjectNode();
        root.putArray("repositories").add(repoSlug.substring(repoSlug.indexOf('/') + 1));
        ObjectNode permissions = root.putObject("permissions");
        PERMISSIONS.forEach(permissions::put);
        try {
            return json.writeValueAsString(root);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot serialise the token request", e);
        }
    }

    private String installationId() throws TransientFailure {
        String id = installationId;
        if (id != null) {
            return id;
        }
        Response response = jwtRequest("GET", "/repos/" + repoSlug + "/installation", null,
                "find the installation of the App");
        String discovered = parse(response.body()).path("id").asText("");
        if (!DIGITS.matcher(discovered).matches()) {
            throw new GitHubUnavailableException("GitHub returned an invalid installation id", null);
        }
        installationId = discovered;
        return discovered;
    }

    private Installation installationOnce() throws TransientFailure {
        Response response = jwtRequest("GET", "/repos/" + repoSlug + "/installation", null,
                "read the installation of the App");
        JsonNode root = parse(response.body());
        Map<String, String> permissions = new java.util.TreeMap<>();
        root.path("permissions").properties().forEach(e -> permissions.put(e.getKey(), e.getValue().asText("")));
        return new Installation(root.path("repository_selection").asText(""), Map.copyOf(permissions));
    }

    // ---- Bot user

    private String slugOnce() throws TransientFailure {
        String known = slug;
        if (known != null) {
            return known;
        }
        botLock.lock();
        try {
            if (slug != null) {
                return slug;
            }
            Response response = jwtRequest("GET", "/app", null, "read the App");
            String found = parse(response.body()).path("slug").asText("");
            if (!SLUG.matcher(found).matches()) {
                throw new GitHubUnavailableException("GitHub returned an invalid App slug", null);
            }
            slug = found;
            return found;
        } finally {
            botLock.unlock();
        }
    }

    private BotUser botUserOnce() throws TransientFailure {
        BotUser known = botUser;
        if (known != null) {
            return known;
        }
        String appSlug = slugOnce();
        botLock.lock();
        try {
            if (botUser != null) {
                return botUser;
            }
            // /users/{login} is not an App endpoint: GitHub answers a JWT there with 401, so use the installation token.
            Response response = request("GET", "/users/" + appSlug + "%5Bbot%5D", null, "look up the bot user", tokenOnce());
            String id = parse(response.body()).path("id").asText("");
            if (!DIGITS.matcher(id).matches()) {
                throw new GitHubUnavailableException("GitHub returned an invalid bot user id", null);
            }
            botUser = new BotUser(appSlug, id);
            return botUser;
        } finally {
            botLock.unlock();
        }
    }

    // ---- HTTP

    /** Runs {@code attempt}, retrying a transient failure with a growing pause. No lock is held while sleeping. */
    private <T> T retrying(Attempt<T> attempt) {
        for (int retry = 0; ; retry++) {
            try {
                return attempt.run();
            } catch (TransientFailure failure) {
                if (retry >= MAX_RETRIES) {
                    throw new GitHubUnavailableException(failure.getMessage(), failure.getCause());
                }
                try {
                    Thread.sleep(200L * (retry + 1));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new GitHubUnavailableException("interrupted during retry", e);
                }
            }
        }
    }

    /** One request authenticated with a new JWT. Maps GitHub's answer to the gateway's exceptions. */
    private Response jwtRequest(String method, String path, String body, String purpose) throws TransientFailure {
        return request(method, path, body, purpose, signer.sign());
    }

    /** One request authenticated with {@code bearer}. Maps GitHub's answer to the gateway's exceptions. */
    private Response request(String method, String path, String body, String purpose, String bearer)
            throws TransientFailure {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(apiBase + path))
                .timeout(REQUEST_TIMEOUT)
                .setHeader("Authorization", "Bearer " + bearer)
                .setHeader("Accept", "application/vnd.github+json")
                .setHeader("X-GitHub-Api-Version", API_VERSION)
                .setHeader("User-Agent", USER_AGENT);
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.setHeader("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        }
        HttpResponse<String> response;
        try {
            response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new TransientFailure("failed to " + purpose + ": " + redactor().redact(e.getMessage()), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GitHubUnavailableException("HTTP request interrupted", e);
        }
        int status = response.statusCode();
        String where = method + " " + path;
        if (status >= 500) {
            throw new TransientFailure("GitHub server error: HTTP " + status + " to " + purpose, null);
        }
        if (status == 403 || status == 429) {
            checkRateLimit(status, response.headers());
        }
        if (status == 401 || status == 403 || status == 404) {
            throw new GitHubAuthException("GitHub rejected the App credentials (HTTP " + status + githubReason(response.body())
                    + ") to " + purpose + " (" + where + "); check the client ID, the private key, that the App is"
                    + " installed on the repository, and the system clock");
        }
        if (status < 200 || status > 299) {
            throw new GitHubUnavailableException("unexpected HTTP " + status + " from GitHub to " + purpose, null);
        }
        return new Response(status, response.headers(), response.body());
    }

    private void checkRateLimit(int status, HttpHeaders headers) {
        Optional<String> retryAfter = headers.firstValue("Retry-After");
        if (retryAfter.isPresent()) {
            try {
                throw new RateLimitedException(clock.instant().plusSeconds(Long.parseLong(retryAfter.get().trim())));
            } catch (NumberFormatException ignored) {
                // fall through to the other signals
            }
        }
        Optional<String> remaining = headers.firstValue("X-RateLimit-Remaining");
        Optional<String> reset = headers.firstValue("X-RateLimit-Reset");
        if (remaining.isPresent() && "0".equals(remaining.get().trim()) && reset.isPresent()) {
            try {
                throw new RateLimitedException(Instant.ofEpochSecond(Long.parseLong(reset.get().trim())));
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        if (status == 429) {
            throw new RateLimitedException(clock.instant().plus(Duration.ofMinutes(1)));
        }
    }

    /** GitHub's own {@code message}, as {@code ": <message>"}, or empty. */
    private String githubReason(String body) {
        String message = parse(body).path("message").asText("");
        return message.isBlank() ? "" : ": " + redactor().redact(message);
    }

    private JsonNode parse(String text) {
        if (text == null || text.isBlank()) {
            return json.nullNode();
        }
        try {
            return json.readTree(text);
        } catch (JsonProcessingException e) {
            return json.nullNode();
        }
    }

    private SecretRedactor redactor() {
        return new SecretRedactor(secretValues());
    }

    private static String requireDigits(String id) {
        if (!DIGITS.matcher(id).matches()) {
            throw new IllegalArgumentException("the GitHub App installation id must be numeric");
        }
        return id;
    }
}
