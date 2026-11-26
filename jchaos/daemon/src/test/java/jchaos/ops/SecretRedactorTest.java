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
    void masksGitHubTokenShapes() {
        assertThat(redactor.redact("token ghp_0123456789abcdefABCDEF here")).isEqualTo("token *** here");
        assertThat(redactor.redact("t=gho_0123456789abcdefABCDEF")).isEqualTo("t=***");
        assertThat(redactor.redact("github_pat_11ABCDEFG0123456789_abcdefghijkl end")).isEqualTo("*** end");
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
