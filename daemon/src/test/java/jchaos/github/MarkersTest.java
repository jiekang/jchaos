package jchaos.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import jchaos.github.Markers.BackportMarker;
import jchaos.github.Markers.ReleaseMarker;
import jchaos.github.Markers.Role;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Golden tests: the marker format is parsed by the recovery pass, so it must never change silently. */
class MarkersTest {

    private static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";

    @Test
    void backportMarkerGolden() {
        String rendered = Markers.render(new BackportMarker("JDK-8212345", COMMIT));

        assertThat(rendered)
                .isEqualTo("<!-- jchaos:v1 {\"bug_id\":\"JDK-8212345\",\"commit\":\"" + COMMIT + "\"} -->");
    }

    @Test
    void releaseMarkersGolden() {
        assertThat(Markers.render(new ReleaseMarker("jdk-11.0.34-ga", Role.BUMP)))
                .isEqualTo("<!-- jchaos:v1 {\"release\":\"jdk-11.0.34-ga\"} -->");
        assertThat(Markers.render(new ReleaseMarker("jdk-11.0.34-ga", Role.REPORT)))
                .isEqualTo("<!-- jchaos:v1 {\"release\":\"jdk-11.0.34-ga\",\"issue\":\"report\"} -->");
        assertThat(Markers.render(new ReleaseMarker("jdk-11.0.34-ga", Role.FAILURE)))
                .isEqualTo("<!-- jchaos:v1 {\"release\":\"jdk-11.0.34-ga\",\"issue\":\"failure\"} -->");
    }

    @Test
    void renderThenFindRoundTrips() {
        List<Markers.Marker> markers = List.of(
                new BackportMarker("JDK-8212345", COMMIT),
                new ReleaseMarker("jdk-11.0.34-ga", Role.BUMP),
                new ReleaseMarker("jdk-11.0.34-ga", Role.REPORT),
                new ReleaseMarker("jdk-11.0.34-ga", Role.FAILURE));

        for (Markers.Marker marker : markers) {
            String body = "Some text\n\n" + Markers.render(marker) + "\nmore text";
            assertThat(Markers.find(body)).contains(marker);
        }
    }

    @Test
    void findsTheMarkerInsideALongBodyAndTakesTheFirstValidOne() {
        String first = Markers.render(new BackportMarker("JDK-8212345", COMMIT));
        String second = Markers.render(new BackportMarker("JDK-8999999", COMMIT));
        String body = "intro\n<!-- not a marker -->\n" + first + "\n" + second;

        assertThat(Markers.find(body)).contains(new BackportMarker("JDK-8212345", COMMIT));
        assertThat(Markers.findAll(body)).hasSize(2);
    }

    @Test
    void invalidMarkerIsSkippedAndALaterValidOneIsUsed() {
        String invalid = "<!-- jchaos:v1 {\"bug_id\":\"JDK-1\",\"commit\":\"abc\"} -->";
        String valid = Markers.render(new BackportMarker("JDK-8212345", COMMIT));

        assertThat(Markers.find(invalid + "\n" + valid)).contains(new BackportMarker("JDK-8212345", COMMIT));
    }

    @Test
    void nullAndMarkerlessBodiesHaveNoMarker() {
        assertThat(Markers.find(null)).isEmpty();
        assertThat(Markers.find("")).isEmpty();
        assertThat(Markers.find("no marker here")).isEmpty();
        assertThat(Markers.findAll(null)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        // wrong version tag
        "<!-- jchaos:v2 {\"release\":\"jdk-11.0.34-ga\"} -->",
        // not JSON
        "<!-- jchaos:v1 {not json} -->",
        // unknown extra key
        "<!-- jchaos:v1 {\"release\":\"jdk-11.0.34-ga\",\"x\":\"y\"} -->",
        // unknown issue role
        "<!-- jchaos:v1 {\"release\":\"jdk-11.0.34-ga\",\"issue\":\"other\"} -->",
        // bug id too short
        "<!-- jchaos:v1 {\"bug_id\":\"JDK-123456\",\"commit\":\"0123456789abcdef0123456789abcdef01234567\"} -->",
        // abbreviated commit
        "<!-- jchaos:v1 {\"bug_id\":\"JDK-8212345\",\"commit\":\"0123456\"} -->",
        // upper-case commit
        "<!-- jchaos:v1 {\"bug_id\":\"JDK-8212345\",\"commit\":\"0123456789ABCDEF0123456789ABCDEF01234567\"} -->",
        // missing key
        "<!-- jchaos:v1 {\"bug_id\":\"JDK-8212345\"} -->",
        // non-string value
        "<!-- jchaos:v1 {\"release\":11} -->",
        // release name with characters outside the allowlist
        "<!-- jchaos:v1 {\"release\":\"a b\"} -->",
        "<!-- jchaos:v1 {\"release\":\"../x\"} -->",
        // marker split over lines
        "<!-- jchaos:v1 {\"release\":\n\"jdk-11.0.34-ga\"} -->",
        // empty object, array, scalar
        "<!-- jchaos:v1 {} -->",
    })
    void invalidMarkersAreIgnored(String body) {
        assertThat(Markers.find(body)).isEmpty();
    }

    @Test
    void recordsRejectInvalidValuesAtConstruction() {
        assertThatThrownBy(() -> new BackportMarker("JDK-8212345", "abc")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BackportMarker("8212345", COMMIT)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BackportMarker(null, COMMIT)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReleaseMarker("x --> <script>", Role.BUMP))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReleaseMarker("jdk-11.0.34-ga", null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
