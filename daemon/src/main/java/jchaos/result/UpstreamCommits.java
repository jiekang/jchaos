package jchaos.result;

import java.util.Optional;
import jchaos.git.MirrorManager;

/** What {@link ResultChecker} needs to know about the upstream repository, so that the checks stay unit-testable. */
public interface UpstreamCommits {

    /** Whether {@code sha} is a commit reachable from the upstream master tip. */
    boolean isUpstream(String sha);

    /** The subject of the commit, or empty if there is no such commit. */
    Optional<String> subject(String sha);

    /** The implementation on the mirror (architecture 9). */
    static UpstreamCommits of(MirrorManager mirror) {
        return new UpstreamCommits() {
            @Override
            public boolean isUpstream(String sha) {
                return mirror.exists(sha) && mirror.isAncestor(sha, MirrorManager.UPSTREAM_MASTER);
            }

            @Override
            public Optional<String> subject(String sha) {
                return mirror.subject(sha);
            }
        };
    }
}
