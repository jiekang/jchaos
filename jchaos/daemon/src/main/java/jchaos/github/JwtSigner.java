package jchaos.github;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.Signature;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;

/**
 * Signs the short-lived JWT that authenticates the daemon as the GitHub App (RS256). {@code iat} is a minute in the
 * past to allow for clock drift, {@code exp} is nine minutes ahead (GitHub accepts at most ten) and {@code iss} is the
 * App's client ID. The token is never logged or kept: callers sign a new one when they need it.
 */
public final class JwtSigner {

    static final Duration IAT_ALLOWANCE = Duration.ofSeconds(60);
    static final Duration LIFETIME = Duration.ofMinutes(9);

    private static final String HEADER = "{\"alg\":\"RS256\",\"typ\":\"JWT\"}";
    private static final Base64.Encoder BASE64URL = Base64.getUrlEncoder().withoutPadding();

    private final String clientId;
    private final PrivateKey key;
    private final Clock clock;
    private final ObjectMapper json = new ObjectMapper();

    public JwtSigner(String clientId, PrivateKey key, Clock clock) {
        this.clientId = clientId;
        this.key = key;
        this.clock = clock;
    }

    /** A freshly signed JWT, valid from a minute ago until nine minutes from now. */
    public String sign() {
        Instant now = clock.instant();
        ObjectNode claims = json.createObjectNode();
        claims.put("iat", now.minus(IAT_ALLOWANCE).getEpochSecond());
        claims.put("exp", now.plus(LIFETIME).getEpochSecond());
        claims.put("iss", clientId);
        String signingInput;
        try {
            signingInput = encode(HEADER) + "." + encode(json.writeValueAsString(claims));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot serialise the JWT claims", e);
        }
        try {
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(key);
            signature.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signingInput + "." + BASE64URL.encodeToString(signature.sign());
        } catch (GeneralSecurityException e) {
            // the message of a signing failure can describe the key: say only that it failed
            throw new IllegalStateException("cannot sign the GitHub App JWT");
        }
    }

    private static String encode(String text) {
        return BASE64URL.encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public String toString() {
        return "JwtSigner[]";
    }
}
