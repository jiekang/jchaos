package jchaos.github;

import java.time.Instant;
import java.util.Optional;
import java.util.Set;

/**
 * An issue as GitHub reports it. {@code body} is untrusted text.
 *
 * @param number    the issue number
 * @param title     the title
 * @param body      the body, possibly empty
 * @param open      whether the issue is open
 * @param labels    the label names
 * @param updatedAt {@code updated_at}
 */
public record IssueSnapshot(
        int number, String title, String body, boolean open, Set<String> labels, Instant updatedAt) {

    public IssueSnapshot {
        labels = Set.copyOf(labels);
    }

    /** The first marker in the body, if any. */
    public Optional<Markers.Marker> marker() {
        return Markers.find(body);
    }
}
