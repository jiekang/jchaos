package jchaos.supervisor;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import jchaos.config.JchaosConfig;
import jchaos.github.GitHubAuthException;
import jchaos.github.GitHubGateway;
import jchaos.github.PullSnapshot;
import jchaos.github.RateLimitedException;
import jchaos.watch.CiEvidenceStore;
import org.jboss.logging.Logger;

/**
 * The retention sweep of the daemon-private CI evidence (architecture 9): deletes every
 * {@code ci-evidence/<pr>-<head_sha>-<run_id>/} whose head SHA is no longer the PR head, whose PR is not open, or that
 * is older than {@code retention.job-logs}. The immediate cleanup when a PR is merged or closed is
 * {@code CiEvidenceService.cleanup}; this is the backstop, and it asks GitHub, not SQLite.
 *
 * <p>Deletion is by the recorded path and never follows a symbolic link ({@link CiEvidenceStore#delete}). A PR that
 * GitHub cannot be asked about (an outage, a rate limit) leaves its directories for the next sweep.
 */
@ApplicationScoped
public class CiEvidenceSweep {

    private static final Logger LOG = Logger.getLogger(CiEvidenceSweep.class);

    private final CiEvidenceStore evidence;
    private final GitHubGateway gateway;
    private final JchaosConfig config;

    @Inject
    public CiEvidenceSweep(CiEvidenceStore evidence, GitHubGateway gateway, JchaosConfig config) {
        this.evidence = evidence;
        this.gateway = gateway;
        this.config = config;
    }

    /**
     * Runs one sweep.
     *
     * @return how many directories were deleted
     */
    public int run(Instant now) {
        Map<Integer, Optional<PullSnapshot>> pulls = new HashMap<>();
        int deleted = 0;
        for (CiEvidenceStore.Entry entry : evidence.entries()) {
            try {
                if (expired(entry, now) || superseded(entry, pulls)) {
                    evidence.delete(entry);
                    deleted++;
                }
            } catch (RateLimitedException | GitHubAuthException e) {
                LOG.warnf("CI evidence sweep stopped: %s", e.getClass().getSimpleName());
                break;
            } catch (IOException | RuntimeException e) {
                LOG.warnf("CI evidence of PR #%d not swept: %s", entry.prNumber(), e.getClass().getSimpleName());
            }
        }
        return deleted;
    }

    private boolean expired(CiEvidenceStore.Entry entry, Instant now) throws IOException {
        return !evidence.modified(entry).plus(config.retention().jobLogs()).isAfter(now);
    }

    /** The PR is not open, or its head is not the head of the evidence. */
    private boolean superseded(CiEvidenceStore.Entry entry, Map<Integer, Optional<PullSnapshot>> pulls) {
        Optional<PullSnapshot> pull = pulls.computeIfAbsent(entry.prNumber(), gateway::pull);
        return pull.isEmpty() || !pull.get().open() || !pull.get().headSha().equals(entry.headSha());
    }
}
