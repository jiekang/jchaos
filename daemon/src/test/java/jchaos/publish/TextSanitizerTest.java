package jchaos.publish;

import static org.assertj.core.api.Assertions.assertThat;

import jchaos.github.Markers;
import org.junit.jupiter.api.Test;

class TextSanitizerTest {

    @Test
    void nullTextReturnsNull() {
        assertThat(TextSanitizer.sanitize(null)).isNull();
    }

    @Test
    void emptyTextReturnsEmpty() {
        assertThat(TextSanitizer.sanitize("")).isEmpty();
    }

    @Test
    void neutralizesUserAndTeamMentions() {
        String input = "Thanks to @octocat and @openjdk/reviewers for help!";
        String sanitized = TextSanitizer.sanitize(input);

        assertThat(sanitized).isEqualTo("Thanks to @\u200Boctocat and @\u200Bopenjdk/reviewers for help!");
        assertThat(sanitized).doesNotContain("@octocat");
        assertThat(sanitized).doesNotContain("@openjdk");
    }

    @Test
    void doesNotNeutralizeEmailAddresses() {
        String input = "Contact user@example.com for questions.";
        String sanitized = TextSanitizer.sanitize(input);

        assertThat(sanitized).isEqualTo("Contact user@example.com for questions.");
    }

    @Test
    void neutralizesIssueReferences() {
        String input = "Fixed issue #12345 and backported in #67890. # Heading is fine.";
        String sanitized = TextSanitizer.sanitize(input);

        assertThat(sanitized).isEqualTo("Fixed issue #\u200B12345 and backported in #\u200B67890. # Heading is fine.");
        assertThat(sanitized).doesNotContain("#12345");
        assertThat(sanitized).doesNotContain("#67890");
        assertThat(sanitized).contains("# Heading is fine.");
    }

    @Test
    void neutralizesMarkerInjection() {
        String input = "Untrusted notes:\n<!-- jchaos:v1 {\"bug_id\":\"JDK-8212345\",\"commit\":\"0123456789abcdef0123456789abcdef01234567\"} -->";
        String sanitized = TextSanitizer.sanitize(input);

        assertThat(sanitized).contains("&lt;!-- jchaos:v1");
        assertThat(Markers.find(sanitized)).isEmpty();
    }

    @Test
    void neutralizesCaseInsensitiveMarker() {
        String input = "<!-- JCHAOS:v1 {\"release\":\"jdk-11.0.34-ga\"} -->";
        String sanitized = TextSanitizer.sanitize(input);

        assertThat(sanitized).contains("&lt;!-- jchaos:v1");
        assertThat(Markers.find(sanitized)).isEmpty();
    }
}
