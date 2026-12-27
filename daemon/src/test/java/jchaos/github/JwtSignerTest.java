package jchaos.github;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Signature;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class JwtSignerTest {

    private static final Instant NOW = Instant.parse("2026-12-02T12:00:00Z");
    private static final String CLIENT_ID = "Iv23liTestClientId";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static KeyPair pair;

    @BeforeAll
    static void generateKey() {
        pair = AppKeys.rsa(2048);
    }

    private String jwt() {
        return new JwtSigner(CLIENT_ID, pair.getPrivate(), Clock.fixed(NOW, ZoneOffset.UTC)).sign();
    }

    private static JsonNode part(String jwt, int index) throws Exception {
        return JSON.readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[index]));
    }

    @Test
    void headerIsRs256Jwt() throws Exception {
        String jwt = jwt();

        String header = new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[0]), StandardCharsets.UTF_8);
        assertThat(header).isEqualTo("{\"alg\":\"RS256\",\"typ\":\"JWT\"}");
    }

    @Test
    void claimsHaveIssuedAtAMinuteAgoExpiryNineMinutesAheadAndTheClientIdAsIssuer() throws Exception {
        JsonNode claims = part(jwt(), 1);

        assertThat(claims.path("iat").asLong()).isEqualTo(NOW.minusSeconds(60).getEpochSecond());
        assertThat(claims.path("exp").asLong()).isEqualTo(NOW.plus(Duration.ofMinutes(9)).getEpochSecond());
        assertThat(claims.path("iss").asText()).isEqualTo(CLIENT_ID);
        assertThat(claims).hasSize(3);
    }

    @Test
    void lifetimeIsNoMoreThanTenMinutes() throws Exception {
        JsonNode claims = part(jwt(), 1);

        assertThat(claims.path("exp").asLong() - claims.path("iat").asLong())
                .isLessThanOrEqualTo(Duration.ofMinutes(10).toSeconds());
    }

    @Test
    void signatureVerifiesWithThePublicKeyAndIsBase64UrlWithoutPadding() throws Exception {
        String jwt = jwt();
        String[] parts = jwt.split("\\.");

        assertThat(parts).hasSize(3);
        assertThat(jwt).doesNotContain("=", "+", "/");
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(pair.getPublic());
        verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertThat(verifier.verify(Base64.getUrlDecoder().decode(parts[2]))).isTrue();
    }

    @Test
    void signatureDoesNotVerifyWithAnotherKey() throws Exception {
        String[] parts = jwt().split("\\.");

        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(AppKeys.rsa(2048).getPublic());
        verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertThat(verifier.verify(Base64.getUrlDecoder().decode(parts[2]))).isFalse();
    }

    @Test
    void toStringShowsNothing() {
        assertThat(new JwtSigner(CLIENT_ID, pair.getPrivate(), Clock.systemUTC()).toString())
                .doesNotContain(CLIENT_ID);
    }
}
