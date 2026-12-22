package jchaos.gate;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Clock;
import java.util.Optional;
import jchaos.config.JchaosConfig;
import jchaos.github.GitHubGateway;
import jchaos.github.OpContext;
import jchaos.github.RerunResult;
import jchaos.store.CiRun;
import jchaos.store.Durability;
import jchaos.store.StateStore;
import jchaos.watch.CiEvidenceStore;
import org.jboss.logging.Logger;

/**
 * Runs the failed jobs of a PR's CI run again instead of the whole run (architecture 8.3). The run keeps its id and
 * the head commit does not change, so nothing that is keyed on the head (review, approval, merge-train position) is
 * lost. What the daemon recorded of the failed attempt is dropped, so that it never decides on the old result.
 */
public final class CiRerun {

    private static final Logger LOG = Logger.getLogger(CiRerun.class);

    private CiRerun() {}

    /**
     * Re-runs the failed jobs of the recorded run of {@code headSha}, if there is a completed one.
     *
     * <p>On success the {@code ci_runs} row is set to {@code queued} with no conclusion, no failed jobs and no
     * waiver, so that the next watch cycle polls the run again, and the cached failure log and the {@code ci-assess}
     * evidence of the failed attempt are deleted.
     *
     * @return {@code true} if GitHub accepted the re-run; {@code false} if there is no completed run to re-run (no
     *         run was ever seen, the run is still in progress, GitHub refused), and the caller has to retrigger CI
     *         another way
     */
    public static boolean rerunFailedJobs(
            StateStore store,
            GitHubGateway gateway,
            JchaosConfig config,
            Clock clock,
            OpContext ctx,
            int prNumber,
            String headSha) {
        Optional<CiRun> recorded = store.ciRun(prNumber, headSha)
                .filter(r -> r.runId().isPresent())
                .filter(r -> "completed".equalsIgnoreCase(r.status().orElse("")));
        if (recorded.isEmpty()) {
            return false;
        }
        CiRun run = recorded.get();
        long runId = run.runId().getAsLong();

        if (gateway.rerunFailedJobs(ctx, runId) != RerunResult.ACCEPTED) {
            LOG.warnf("GitHub did not re-run the failed jobs of run %d of PR #%d", runId, prNumber);
            return false;
        }

        store.run(Durability.NORMAL, writer -> writer.upsertCiRun(new CiRun(
                prNumber,
                headSha,
                run.runId(),
                run.baseSha(),
                Optional.of("queued"),
                Optional.empty(),
                Optional.empty(),
                clock.instant())));

        try {
            Files.deleteIfExists(CiTracker.failureLogFile(config, prNumber, headSha));
            CiEvidenceStore evidence = new CiEvidenceStore(config);
            for (CiEvidenceStore.Entry entry : evidence.entries()) {
                if (entry.prNumber() == prNumber && entry.headSha().equals(headSha)) {
                    evidence.delete(entry);
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.warnf("could not delete the CI evidence of the failed attempt of run %d", runId);
        }
        return true;
    }
}
