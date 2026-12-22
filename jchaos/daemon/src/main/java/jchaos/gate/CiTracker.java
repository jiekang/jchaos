package jchaos.gate;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import jchaos.config.JchaosConfig;
import jchaos.github.Conditional;
import jchaos.github.GitHubGateway;
import jchaos.github.WorkflowJob;
import jchaos.github.WorkflowRun;
import jchaos.store.Candidate;
import jchaos.store.CiRun;
import jchaos.store.Durability;
import jchaos.store.EventTypes;
import jchaos.store.NewEvent;
import jchaos.store.StateStore;
import org.jboss.logging.Logger;

/**
 * Tracks GitHub Actions CI runs for backport and release branches (architecture 8.3, WP4.4).
 */
@ApplicationScoped
public class CiTracker {

    private static final Logger LOG = Logger.getLogger(CiTracker.class);
    private static final int MAX_LOG_BYTES = 200 * 1024;

    private final StateStore store;
    private final GitHubGateway gateway;
    private final JchaosConfig config;
    private final Clock clock;
    private final ObjectMapper json;
    private final jchaos.git.MirrorManager mirror;

    @Inject
    public CiTracker(StateStore store, GitHubGateway gateway, JchaosConfig config, Clock clock, jchaos.git.MirrorManager mirror) {
        this.store = store;
        this.gateway = gateway;
        this.config = config;
        this.clock = clock;
        this.mirror = mirror;
        this.json = new ObjectMapper();
    }

    public CiTracker(StateStore store, GitHubGateway gateway, JchaosConfig config, Clock clock) {
        this(store, gateway, config, clock, null);
    }

    /**
     * Polls GitHub Actions workflow runs for the given PR and head SHA, caches results in {@code ci_runs},
     * and downloads failure logs if any job failed.
     *
     * @param prNumber the pull request number
     * @param headSha  the head commit SHA
     * @return the observed CI run, if any run exists on GitHub
     */
    public Optional<CiRun> pollCi(int prNumber, String headSha) {
        return pollCi(prNumber, headSha, Optional.empty());
    }

    /**
     * Polls GitHub Actions workflow runs for the given PR and head SHA with an explicit base SHA, caches results in {@code ci_runs},
     * and downloads failure logs if any job failed.
     *
     * @param prNumber the pull request number
     * @param headSha  the head commit SHA
     * @param baseSha  the base commit SHA, if known
     * @return the observed CI run, if any run exists on GitHub
     */
    public Optional<CiRun> pollCi(int prNumber, String headSha, Optional<String> baseSha) {
        String etagKey = "ci_etag:" + headSha;
        Optional<String> etag = store.syncState(etagKey);
        Conditional<List<WorkflowRun>> response = gateway.workflowRuns(headSha, etag);

        if (!response.modified()) {
            return store.ciRun(prNumber, headSha);
        }

        response.etag().ifPresentOrElse(
                newEtag -> store.run(Durability.NORMAL, writer -> writer.putSyncState(etagKey, newEtag)),
                () -> store.run(Durability.NORMAL, writer -> writer.removeSyncState(etagKey)));

        List<WorkflowRun> runs = response.value().orElse(List.of());
        if (runs.isEmpty()) {
            return Optional.empty();
        }

        WorkflowRun run = runs.get(0);
        List<WorkflowJob> jobs = gateway.workflowJobs(run.runId());

        List<String> failedJobNames = new ArrayList<>();
        Optional<Long> firstFailedJobId = Optional.empty();

        for (WorkflowJob job : jobs) {
            String conclusion = job.conclusion().orElse("");
            if ("failure".equalsIgnoreCase(conclusion) || "cancelled".equalsIgnoreCase(conclusion) || "timed_out".equalsIgnoreCase(conclusion)) {
                failedJobNames.add(job.name());
                if (firstFailedJobId.isEmpty()) {
                    firstFailedJobId = Optional.of(job.jobId());
                }
            }
        }

        Optional<String> failedJobsJson = Optional.empty();
        if (!failedJobNames.isEmpty()) {
            try {
                failedJobsJson = Optional.of(json.writeValueAsString(failedJobNames));
            } catch (Exception e) {
                LOG.warn("failed to serialize failed job names", e);
            }
        }

        Optional<String> resolvedBaseSha = baseSha;
        if (resolvedBaseSha.isEmpty() && mirror != null) {
            try {
                resolvedBaseSha = mirror.resolve(mirror.originBase());
            } catch (Exception e) {
                // mirror not initialized or ref does not exist
            }
        }
        if (resolvedBaseSha.isEmpty()) {
            resolvedBaseSha = store.ciRun(prNumber, headSha).flatMap(CiRun::baseSha);
        }

        CiRun ciRun = new CiRun(
                prNumber,
                headSha,
                OptionalLong.of(run.runId()),
                resolvedBaseSha,
                Optional.of(run.status()),
                run.conclusion(),
                failedJobsJson,
                clock.instant());

        store.run(Durability.NORMAL, writer -> {
            // an observation that changes nothing (the same run, status and conclusion) is not a new event
            boolean changed = writer.ciRun(prNumber, headSha)
                    .map(previous -> !previous.runId().equals(ciRun.runId())
                            || !previous.status().equals(ciRun.status())
                            || !previous.conclusion().equals(ciRun.conclusion()))
                    .orElse(true);
            writer.upsertCiRun(ciRun);
            if (changed) {
                NewEvent observed = NewEvent.of(EventTypes.CI_RUN_OBSERVED)
                        .with("pr", prNumber)
                        .with("head_sha", headSha)
                        .with("run_id", run.runId())
                        .with("status", run.status())
                        .with("conclusion", run.conclusion().orElse(""))
                        .with("failed_jobs", failedJobNames);
                Optional<String> bugId = writer.candidateByPr(prNumber).map(Candidate::bugId);
                writer.appendEvent(bugId.map(observed::bug).orElse(observed));
            }
        });

        // Download failure log if needed and not already cached
        if (firstFailedJobId.isPresent() && readFailureLog(prNumber, headSha).isEmpty()) {
            try {
                String logContent = gateway.jobLog(firstFailedJobId.get(), MAX_LOG_BYTES);
                saveFailureLog(prNumber, headSha, logContent);
            } catch (Exception e) {
                LOG.warn("failed to download CI failure log for run " + run.runId(), e);
            }
        }

        return Optional.of(ciRun);
    }

    /** The cached failure log of a PR and head SHA: {@code $JCHAOS_HOME/logs/ci/ci-failure-<pr>-<short sha>.log}. */
    static Path failureLogFile(JchaosConfig config, int prNumber, String headSha) {
        return config.home().resolve("logs").resolve("ci")
                .resolve("ci-failure-" + prNumber + "-" + headSha.substring(0, Math.min(8, headSha.length())) + ".log");
    }

    /**
     * Writes the failure log to the designated staging path for the given PR and head SHA.
     */
    public void saveFailureLog(int prNumber, String headSha, String logContent) {
        Path logFile = failureLogFile(config, prNumber, headSha);
        try {
            Files.createDirectories(logFile.getParent());
            Files.writeString(logFile, logContent);
        } catch (IOException e) {
            LOG.warn("failed to write CI failure log to disk", e);
        }
    }

    /**
     * Reads the cached failure log for a PR and head SHA, if present.
     */
    public Optional<String> readFailureLog(int prNumber, String headSha) {
        Path logFile = failureLogFile(config, prNumber, headSha);
        if (Files.exists(logFile)) {
            try {
                return Optional.of(Files.readString(logFile));
            } catch (IOException e) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }
}
