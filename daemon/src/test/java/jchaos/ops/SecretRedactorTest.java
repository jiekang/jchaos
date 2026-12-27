package jchaos.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** "No secret in logs" (architecture 11, 12). */
class SecretRedactorTest {

    private static final String GITHUB = "exact-github-value-1";
    private static final String BOB = "exact-bob-value-2";

    private final SecretRedactor redactor =
            SecretRedactor.forEnvironment(Map.of("GITHUB_API_KEY", GITHUB, "BOB_API_KEY", BOB));

    @Test
    void masksTheExactValuesOfTheConfiguredSecrets() {
        String out = redactor.redact("calling with " + GITHUB + " and " + BOB + " twice " + GITHUB);

        assertThat(out).isEqualTo("calling with *** and *** twice ***");
    }

    @Test
    void masksUrlEncodedAndBase64EncodedFormsOfSecrets() {
        SecretRedactor r = new SecretRedactor(List.of("my secret token+1/2="));
        String raw = "my secret token+1/2=";
        String urlEncoded = java.net.URLEncoder.encode(raw, java.nio.charset.StandardCharsets.UTF_8);
        String b64 = java.util.Base64.getEncoder().encodeToString(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String basicHeader = java.util.Base64.getEncoder().encodeToString(("x-access-token:" + raw).getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertThat(r.redact("url=" + urlEncoded)).isEqualTo("url=***");
        assertThat(r.redact("b64=" + b64)).isEqualTo("b64=***");
        assertThat(r.redact("auth=" + basicHeader)).isEqualTo("auth=***");
    }

    @Test
    void masksGitHubTokenShapes() {
        assertThat(redactor.redact("token ghp_0123456789abcdefABCDEF here")).isEqualTo("token *** here");
        assertThat(redactor.redact("t=gho_0123456789abcdefABCDEF")).isEqualTo("t=***");
        assertThat(redactor.redact("github_pat_11ABCDEFG0123456789_abcdefghijkl end")).isEqualTo("*** end");
    }

    @Test
    void masksInstallationTokenShape() {
        assertThat(redactor.redact("token ghs_0123456789abcdefABCDEF here")).isEqualTo("token *** here");
    }

    @Test
    void masksJwtShape() {
        String jwt = "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJJdjIzbGkiLCJpYXQiOjE3MzMwNDAwMDB9.c2lnbmF0dXJlLV8t";

        assertThat(redactor.redact("jwt " + jwt + " sent")).isEqualTo("jwt *** sent");
        assertThat(redactor.redact("a.b.c and eyJ without dots")).isEqualTo("a.b.c and eyJ without dots");
    }

    @Test
    void masksPemPrivateKeyBlocksOfEveryKeyType() {
        for (String type : List.of("RSA PRIVATE KEY", "PRIVATE KEY", "ENCRYPTED PRIVATE KEY", "EC PRIVATE KEY")) {
            String pem = "-----BEGIN " + type + "-----\nMIIEvQIBADANBgkqhkiG9w0BAQEFAASC\nline2/+=\n-----END " + type + "-----";

            assertThat(redactor.redact("key:\n" + pem + "\nafter")).isEqualTo("key:\n***\nafter");
        }
    }

    @Test
    void leavesPublicKeysAndLoosePemMarkersAlone() {
        String text = "-----BEGIN PUBLIC KEY-----\nMFkw\n-----END PUBLIC KEY-----";

        assertThat(redactor.redact(text)).isEqualTo(text);
        assertThat(redactor.redact("-----BEGIN RSA PRIVATE KEY----- without an end")).isEqualTo("-----BEGIN RSA PRIVATE KEY----- without an end");
    }

    @Test
    void masksAuthorizationHeadersButKeepsTheHeaderName() {
        assertThat(redactor.redact("Authorization: Bearer abc.def.ghi")).isEqualTo("Authorization: ***");
        assertThat(redactor.redact("authorization=token sometoken")).isEqualTo("authorization=***");
        assertThat(redactor.redact("sent Bearer abcdefghijklmnop0123 ok")).isEqualTo("sent Bearer *** ok");
    }

    @Test
    void masksCredentialsInUrls() {
        assertThat(redactor.redact("clone https://user:pa55word@github.com/o/r.git"))
                .isEqualTo("clone https://***@github.com/o/r.git");
    }

    @Test
    void leavesOrdinaryTextAlone() {
        String text = "job 01J0 finished in 12s; see https://github.com/o/r/issues/1 and the word bearer";

        assertThat(redactor.redact(text)).isEqualTo(text);
        assertThat(redactor.redact("")).isEmpty();
        assertThat(redactor.redact(null)).isNull();
    }

    @Test
    void shortOrMissingValuesAreNotMasked() {
        SecretRedactor none = SecretRedactor.forEnvironment(Map.of("GITHUB_API_KEY", "ab"));

        assertThat(none.redact("ab abc")).isEqualTo("ab abc");
    }

    @Test
    void longestSecretIsMaskedAsAWhole() {
        SecretRedactor r = new SecretRedactor(List.of("secret", "secret-and-more"));

        assertThat(r.redact("x secret-and-more y")).isEqualTo("x *** y");
    }
}
