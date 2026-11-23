package jchaos.github;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The one place that renders and parses the machine-readable {@code <!-- jchaos:v1 {...} -->} markers that the daemon
 * puts into issue and PR bodies (architecture 4.2, 5.4.2, 3.4.1). Recovery adopts existing GitHub objects by these
 * markers, so the format is frozen by golden tests ({@code MarkersTest}).
 *
 * <p>Formats (compact JSON, keys in this order, no whitespace inside the object):
 *
 * <pre>
 * &lt;!-- jchaos:v1 {"bug_id":"JDK-8212345","commit":"&lt;40 hex&gt;"} --&gt;     candidate issue and backport PR
 * &lt;!-- jchaos:v1 {"release":"jdk-11.0.34-ga"} --&gt;                         version-bump PR
 * &lt;!-- jchaos:v1 {"release":"jdk-11.0.34-ga","issue":"report"} --&gt;        [jchaos] Release issue
 * &lt;!-- jchaos:v1 {"release":"jdk-11.0.34-ga","issue":"failure"} --&gt;       [jchaos] Release Failure issue
 * </pre>
 *
 * <p>Parsing is strict. A body is untrusted data, so a marker is accepted only if it is a JSON object with exactly the
 * keys of one of the formats above and every value matches its pattern. Anything else is ignored. The first valid
 * marker of a body wins.
 */
public final class Markers {

    /** Marker version tag. A new format version gets a new tag and never reuses {@code v1}. */
    public static final String VERSION = "v1";

    private static final Pattern BUG_ID = Pattern.compile("JDK-\\d{7,12}");
    private static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}");
    private static final Pattern RELEASE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,99}");
    private static final Pattern MARKER = Pattern.compile("<!-- jchaos:v1 (\\{[^\\r\\n]*?\\}) -->");
    private static final ObjectMapper JSON = new ObjectMapper();

    private Markers() {}

    /** A parsed marker. */
    public sealed interface Marker permits BackportMarker, ReleaseMarker {}

    /**
     * Marks a candidate issue and the backport PR of the same bug.
     *
     * @param bugId  {@code JDK-<7 or more digits>}
     * @param commit full 40-character lower-case SHA of the upstream commit
     */
    public record BackportMarker(String bugId, String commit) implements Marker {
        public BackportMarker {
            require(BUG_ID, bugId, "bug_id");
            require(COMMIT, commit, "commit");
        }
    }

    /**
     * Marks an object of a release: the version-bump PR ({@link Role#BUMP}) or one of the two release issues.
     *
     * @param release the release tag name, for example {@code jdk-11.0.34-ga}
     * @param role    which object of the release carries the marker
     */
    public record ReleaseMarker(String release, Role role) implements Marker {
        public ReleaseMarker {
            require(RELEASE, release, "release");
            if (role == null) {
                throw new IllegalArgumentException("role is required");
            }
        }
    }

    /** Which object of a release a {@link ReleaseMarker} is on. */
    public enum Role {
        /** The version-bump PR. Rendered without an {@code issue} key. */
        BUMP(null),
        /** The {@code [jchaos] Release <tag>} report issue. */
        REPORT("report"),
        /** The {@code [jchaos] Release Failure <tag>} issue. */
        FAILURE("failure");

        private final String issueValue;

        Role(String issueValue) {
            this.issueValue = issueValue;
        }

        String issueValue() {
            return issueValue;
        }

        static Optional<Role> fromIssueValue(String value) {
            for (Role role : values()) {
                if (role.issueValue != null && role.issueValue.equals(value)) {
                    return Optional.of(role);
                }
            }
            return Optional.empty();
        }
    }

    /** Renders the marker comment, without any surrounding newline. */
    public static String render(Marker marker) {
        String json = switch (marker) {
            case BackportMarker m -> "{\"bug_id\":\"" + m.bugId() + "\",\"commit\":\"" + m.commit() + "\"}";
            case ReleaseMarker m -> m.role().issueValue() == null
                    ? "{\"release\":\"" + m.release() + "\"}"
                    : "{\"release\":\"" + m.release() + "\",\"issue\":\"" + m.role().issueValue() + "\"}";
        };
        return "<!-- jchaos:" + VERSION + " " + json + " -->";
    }

    /** The first valid marker found in {@code text} (an issue or PR body), or empty. A {@code null} body has none. */
    public static Optional<Marker> find(String text) {
        List<Marker> all = findAll(text);
        return all.isEmpty() ? Optional.empty() : Optional.of(all.getFirst());
    }

    /** Every valid marker of {@code text}, in order of appearance. Invalid candidates are skipped. */
    public static List<Marker> findAll(String text) {
        List<Marker> found = new ArrayList<>();
        if (text == null) {
            return found;
        }
        Matcher matcher = MARKER.matcher(text);
        while (matcher.find()) {
            parse(matcher.group(1)).ifPresent(found::add);
        }
        return found;
    }

    private static Optional<Marker> parse(String json) {
        JsonNode node;
        try {
            node = JSON.readTree(json);
        } catch (JsonProcessingException e) {
            return Optional.empty();
        }
        if (node == null || !node.isObject()) {
            return Optional.empty();
        }
        Set<String> keys = new HashSet<>();
        for (Iterator<String> it = node.fieldNames(); it.hasNext(); ) {
            keys.add(it.next());
        }
        try {
            if (keys.equals(Set.of("bug_id", "commit"))) {
                return Optional.of(new BackportMarker(text(node, "bug_id"), text(node, "commit")));
            }
            if (keys.equals(Set.of("release"))) {
                return Optional.of(new ReleaseMarker(text(node, "release"), Role.BUMP));
            }
            if (keys.equals(Set.of("release", "issue"))) {
                Optional<Role> role = Role.fromIssueValue(text(node, "issue"));
                if (role.isPresent()) {
                    return Optional.of(new ReleaseMarker(text(node, "release"), role.get()));
                }
            }
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    private static String text(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isTextual()) {
            throw new IllegalArgumentException(key + " is not a string");
        }
        return value.textValue();
    }

    private static void require(Pattern pattern, String value, String name) {
        if (value == null || !pattern.matcher(value).matches()) {
            throw new IllegalArgumentException(name + " has an invalid format");
        }
    }
}
