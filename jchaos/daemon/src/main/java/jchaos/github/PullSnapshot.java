package jchaos.github;

import java.time.Instant;
import java.util.Optional;
import java.util.Set;

/**
 * A pull request as GitHub reports it. {@code title} and {@code body} are untrusted text.
 *
 * @param number         the PR number
 * @param title          the title
 * @param body           the body, possibly empty
 * @param headRef        the head branch name
 * @param headSha        the head commit
 * @param baseRef        the base branch name
 * @param open           whether the PR is open
 * @param merged         whether the PR was merged
 * @param mergeCommitSha the squash commit, once merged
 * @param labels         the label names
 * @param updatedAt      {@code updated_at}
 */
public record PullSnapshot(
        int number,
        String title,
        String body,
        String headRef,
        String headSha,
        String baseRef,
        boolean open,
        boolean merged,
        Optional<String> mergeCommitSha,
        Set<String> labels,
        Instant updatedAt) {

    public PullSnapshot {
        labels = Set.copyOf(labels);
    }

    public Optional<Markers.Marker> marker() {
        return Markers.find(body);
    }
}
