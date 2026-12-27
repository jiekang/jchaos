package jchaos.github;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import jchaos.fakes.MutableClock;
import jchaos.github.GitHubCredentials.BotUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AppCredentialsTest {

    private static final Instant NOW = Instant.parse("2026-12-02T12:00:00Z");
    private static final String CLIENT_ID = "Iv23liTestClientId";
    private static final String MINT = "/app/installations/4242/access_tokens";
    private static final String BOT_PATH = "/users/jchaos-app%5Bbot%5D";

    private static KeyPair pair;

    private WireMockServer wireMock;
    private MutableClock clock;

    @BeforeAll
    static void generateKey() {
        pair = AppKeys.rsa(2048);
    }

    @BeforeEach
    void setUp() {
        wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        wireMock.start();
        clock = new MutableClock(NOW);
    }

    @AfterEach
    void tearDown() {
        wireMock.stop();
    }

    private AppCredentials credentials(Optional<String> installationId) {
        return new AppCredentials(
                CLIENT_ID,
                pair.getPrivate(),
                installationId,
                "jiekang/jchaos",
                clock,
                HttpClient.newHttpClient(),
                URI.create(wireMock.baseUrl()));
    }

    private AppCredentials credentials() {
        return credentials(Optional.of("4242"));
    }

    private static ResponseDefinitionBuilder minted(String token, Instant expiresAt) {
        return aResponse()
                .withStatus(201)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"token\":\"" + token + "\",\"expires_at\":\"" + expiresAt + "\"}");
    }

    private void stubMint(String token, Instant expiresAt) {
        wireMock.stubFor(post(urlPathEqualTo(MINT)).willReturn(minted(token, expiresAt)));
    }

    private int mintCalls() {
        return wireMock.findAll(postRequestedFor(urlPathEqualTo(MINT))).size();
    }

    // ---- Mint and cache

    @Test
    void firstCallMintsAndSecondUsesTheCache() {
        stubMint("ghs_first0123456789abcdef", NOW.plus(Duration.ofHours(1)));
        AppCredentials credentials = credentials();

        assertThat(credentials.token()).isEqualTo("ghs_first0123456789abcdef");
        assertThat(credentials.token()).isEqualTo("ghs_first0123456789abcdef");

        assertThat(mintCalls()).isEqualTo(1);
        assertThat(credentials.kind()).isEqualTo(GitHubCredentials.Kind.APP);
    }

    @Test
    void mintRequestCarriesAVerifiableJwtAndNarrowsToTheRepositoryAndPermissions() throws Exception {
        stubMint("ghs_first0123456789abcdef", NOW.plus(Duration.ofHours(1)));

        credentials().token();

        wireMock.verify(postRequestedFor(urlPathEqualTo(MINT))
                .withHeader("Authorization", matching("Bearer [\\w-]+\\.[\\w-]+\\.[\\w-]+"))
                .withHeader("Accept", matching("application/vnd.github\\+json"))
                .withRequestBody(equalToJson("""
                        {"repositories":["jchaos"],
                         "permissions":{"contents":"write","pull_requests":"write","issues":"write",
                                        "actions":"write","metadata":"read"}}""")));
        LoggedRequest request = wireMock.findAll(postRequestedFor(urlPathEqualTo(MINT))).getFirst();
        String[] jwt = request.getHeader("Authorization").substring("Bearer ".length()).split("\\.");
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(pair.getPublic());
        verifier.update((jwt[0] + "." + jwt[1]).getBytes(StandardCharsets.US_ASCII));
        assertThat(verifier.verify(Base64.getUrlDecoder().decode(jwt[2]))).isTrue();
        assertThat(new ObjectMapper().readTree(Base64.getUrlDecoder().decode(jwt[1])).path("iss").asText())
                .isEqualTo(CLIENT_ID);
    }

    @Test
    void refreshesWhenLessThanFiveMinutesRemain() {
        stubMint("ghs_first0123456789abcdef", NOW.plus(Duration.ofHours(1)));
        AppCredentials credentials = credentials();
        credentials.token();

        clock.set(NOW.plus(Duration.ofMinutes(54)).plusSeconds(59));
        credentials.token();
        assertThat(mintCalls()).isEqualTo(1);

        stubMint("ghs_second012345678901234", NOW.plus(Duration.ofHours(2)));
        clock.set(NOW.plus(Duration.ofMinutes(55)));
        assertThat(credentials.token()).isEqualTo("ghs_second012345678901234");
        assertThat(mintCalls()).isEqualTo(2);
    }

    @Test
    void concurrentCallersShareOneMint() throws Exception {
        wireMock.stubFor(post(urlPathEqualTo(MINT))
                .willReturn(minted("ghs_shared0123456789abcdef", NOW.plus(Duration.ofHours(1))).withFixedDelay(400)));
        AppCredentials credentials = credentials();
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return credentials.token();
                }));
            }
            start.countDown();
            for (Future<String> result : results) {
                assertThat(result.get(10, TimeUnit.SECONDS)).isEqualTo("ghs_shared0123456789abcdef");
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(mintCalls()).isEqualTo(1);
    }

    @Test
    void invalidateForcesANewMint() {
        stubMint("ghs_first0123456789abcdef", NOW.plus(Duration.ofHours(1)));
        AppCredentials credentials = credentials();
        credentials.token();

        credentials.invalidate();
        stubMint("ghs_second012345678901234", NOW.plus(Duration.ofHours(1)));

        assertThat(credentials.token()).isEqualTo("ghs_second012345678901234");
        assertThat(mintCalls()).isEqualTo(2);
    }

    // ---- Errors

    @Test
    void unauthorizedAndNotFoundAreAuthExceptionsWithoutSecrets() {
        for (int status : new int[] {401, 404}) {
            wireMock.resetAll();
            wireMock.stubFor(post(urlPathEqualTo(MINT))
                    .willReturn(aResponse().withStatus(status).withBody("{\"message\":\"Bad credentials\"}")));
            AppCredentials credentials = credentials();

            assertThatThrownBy(credentials::token)
                    .isInstanceOf(GitHubAuthException.class)
                    .hasMessageContaining("HTTP " + status)
                    .hasMessageContaining("Bad credentials")
                    .hasMessageContaining("client ID")
                    .hasMessageNotContaining("Bearer")
                    .hasMessageNotContaining("eyJ");
            assertThat(mintCalls()).isEqualTo(1);
        }
    }

    @Test
    void rateLimitIsRateLimitedException() {
        long reset = NOW.plusSeconds(600).getEpochSecond();
        wireMock.stubFor(post(urlPathEqualTo(MINT))
                .willReturn(aResponse().withStatus(403)
                        .withHeader("X-RateLimit-Remaining", "0")
                        .withHeader("X-RateLimit-Reset", String.valueOf(reset))));
        assertThatThrownBy(() -> credentials().token())
                .isInstanceOfSatisfying(RateLimitedException.class,
                        e -> assertThat(e.resetAt()).isEqualTo(Instant.ofEpochSecond(reset)));

        wireMock.resetAll();
        wireMock.stubFor(post(urlPathEqualTo(MINT))
                .willReturn(aResponse().withStatus(429).withHeader("Retry-After", "120")));
        assertThatThrownBy(() -> credentials().token())
                .isInstanceOfSatisfying(RateLimitedException.class,
                        e -> assertThat(e.resetAt()).isEqualTo(NOW.plusSeconds(120)));
    }

    @Test
    void forbiddenWithoutRateLimitIsAnAuthException() {
        wireMock.stubFor(post(urlPathEqualTo(MINT)).willReturn(aResponse().withStatus(403)));

        assertThatThrownBy(() -> credentials().token()).isInstanceOf(GitHubAuthException.class);
    }

    @Test
    void serverErrorIsRetriedThenUnavailable() {
        wireMock.stubFor(post(urlPathEqualTo(MINT)).willReturn(aResponse().withStatus(503)));

        assertThatThrownBy(() -> credentials().token()).isInstanceOf(GitHubUnavailableException.class);
        assertThat(mintCalls()).isEqualTo(1 + DefaultGitHubGateway.DEFAULT_MAX_RETRIES);
    }

    @Test
    void serverErrorThenSuccessSucceeds() {
        wireMock.stubFor(post(urlPathEqualTo(MINT)).inScenario("flaky")
                .whenScenarioStateIs(com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED)
                .willReturn(aResponse().withStatus(502))
                .willSetStateTo("up"));
        wireMock.stubFor(post(urlPathEqualTo(MINT)).inScenario("flaky")
                .whenScenarioStateIs("up")
                .willReturn(minted("ghs_after0123456789abcdef", NOW.plus(Duration.ofHours(1)))));

        assertThat(credentials().token()).isEqualTo("ghs_after0123456789abcdef");
    }

    @Test
    void networkErrorIsUnavailable() {
        wireMock.stubFor(post(urlPathEqualTo(MINT))
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

        assertThatThrownBy(() -> credentials().token()).isInstanceOf(GitHubUnavailableException.class);
    }

    // ---- Installation id

    @Test
    void discoversTheInstallationIdWhenNotConfigured() {
        wireMock.stubFor(get(urlPathEqualTo("/repos/jiekang/jchaos/installation"))
                .willReturn(aResponse().withBody("{\"id\":4242}")));
        stubMint("ghs_found0123456789abcdef", NOW.plus(Duration.ofHours(1)));
        AppCredentials credentials = credentials(Optional.empty());

        assertThat(credentials.token()).isEqualTo("ghs_found0123456789abcdef");
        credentials.invalidate();
        credentials.token();

        wireMock.verify(1, getRequestedFor(urlPathEqualTo("/repos/jiekang/jchaos/installation")));
        assertThat(mintCalls()).isEqualTo(2);
    }

    @Test
    void rejectsAnInvalidDiscoveredInstallationId() {
        wireMock.stubFor(get(urlPathEqualTo("/repos/jiekang/jchaos/installation"))
                .willReturn(aResponse().withBody("{\"id\":\"../evil\"}")));

        assertThatThrownBy(() -> credentials(Optional.empty()).token())
                .isInstanceOf(GitHubUnavailableException.class)
                .hasMessageContaining("installation id");
        assertThat(mintCalls()).isZero();
    }

    @Test
    void rejectsANonNumericConfiguredInstallationId() {
        assertThatThrownBy(() -> credentials(Optional.of("42/../x")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("42/../x");
    }

    // ---- Bot user

    private void stubApp(String slug) {
        wireMock.stubFor(get(urlPathEqualTo("/app")).willReturn(aResponse().withBody("{\"slug\":\"" + slug + "\"}")));
    }

    @Test
    void botLoginComesFromAppAndIsCached() {
        stubApp("jchaos-app");
        AppCredentials credentials = credentials();

        assertThat(credentials.botLogin()).contains("jchaos-app[bot]");
        assertThat(credentials.botLogin()).contains("jchaos-app[bot]");

        wireMock.verify(1, getRequestedFor(urlPathEqualTo("/app"))
                .withHeader("Authorization", matching("Bearer [\\w-]+\\.[\\w-]+\\.[\\w-]+")));
        wireMock.verify(0, getRequestedFor(urlPathEqualTo(BOT_PATH)));
    }

    @Test
    void botUserLooksUpTheNumericIdOnceAndCaches() {
        stubApp("jchaos-app");
        stubMint("ghs_first0123456789abcdef", NOW.plus(Duration.ofHours(1)));
        wireMock.stubFor(get(urlPathEqualTo(BOT_PATH)).willReturn(aResponse().withBody("{\"id\":987654,\"login\":\"jchaos-app[bot]\"}")));
        AppCredentials credentials = credentials();

        BotUser first = credentials.botUser().orElseThrow();
        BotUser second = credentials.botUser().orElseThrow();

        assertThat(first).isEqualTo(new BotUser("jchaos-app", "987654")).isEqualTo(second);
        assertThat(first.login()).isEqualTo("jchaos-app[bot]");
        assertThat(credentials.botLogin()).contains("jchaos-app[bot]");
        wireMock.verify(1, getRequestedFor(urlPathEqualTo("/app")));
        // /users/{login} rejects a JWT with 401, so the lookup carries the installation token
        wireMock.verify(1, getRequestedFor(urlPathEqualTo(BOT_PATH))
                .withHeader("Authorization", equalTo("Bearer ghs_first0123456789abcdef")));
    }

    @Test
    void rejectsASlugFromTheApiThatFailsValidation() {
        stubApp("Evil/../slug");

        assertThatThrownBy(() -> credentials().botLogin())
                .isInstanceOf(GitHubUnavailableException.class)
                .hasMessageContaining("slug");
        wireMock.verify(0, getRequestedFor(urlPathEqualTo(BOT_PATH)));
    }

    @Test
    void rejectsABotUserIdThatIsNotDigits() {
        stubApp("jchaos-app");
        stubMint("ghs_first0123456789abcdef", NOW.plus(Duration.ofHours(1)));
        wireMock.stubFor(get(urlPathEqualTo(BOT_PATH)).willReturn(aResponse().withBody("{\"id\":\"12x\"}")));

        assertThatThrownBy(() -> credentials().botUser())
                .isInstanceOf(GitHubUnavailableException.class)
                .hasMessageContaining("bot user id");
    }

    // ---- Secrets

    @Test
    void secretValuesAreTheCachedTokenOnlyAndToStringShowsNothing() {
        stubMint("ghs_secret0123456789abcdef", NOW.plus(Duration.ofHours(1)));
        AppCredentials credentials = credentials();
        assertThat(credentials.secretValues()).isEmpty();

        credentials.token();

        assertThat(credentials.secretValues()).containsExactly("ghs_secret0123456789abcdef");
        assertThat(credentials.toString()).doesNotContain("ghs_").doesNotContain(CLIENT_ID);
        credentials.invalidate();
        assertThat(credentials.secretValues()).isEmpty();
    }
}
