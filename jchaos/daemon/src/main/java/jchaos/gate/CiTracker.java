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
import jchaos.store.CiRun;
import jchaos.store.Durability;
import jchaos.store.StateStore;
import org.jboss.logging.Logger;

/**
 * Tracks GitHub Actions CI runs for backport and release branches (architecture 8.3, WP4.4).
 */
@ApplicationScoped
public class CiTracker {

    private static final Logger LOG = Logger.getLogger(CiTracker.class);
    private static final int MAX_LOG_BYTES = 1_000_000;

    private final StateStore store;
    private final GitHubGateway gateway;
    private final JchaosConfig config;
    private final Clock clock;
    private final ObjectMapper json;

    @Inject
    public CiTracker(StateStore store, GitHubGateway gateway, JchaosConfig config, Clock clock) {
        this.store = store;
        this.gateway = gateway;
        this.config = config;
        this.clock = clock;
        this.json = new ObjectMapper();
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
        Conditional<List<WorkflowRun>> response = gateway.workflowRuns(headSha, Optional.empty());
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

        CiRun ciRun = new CiRun(
                prNumber,
                headSha,
                OptionalLong.of(run.runId()),
                Optional.empty(),
                Optional.of(run.status()),
                run.conclusion(),
                failedJobsJson,
                clock.instant());

        store.run(Durability.NORMAL, writer -> writer.upsertCiRun(ciRun));

        // Download failure log if needed
        if (firstFailedJobId.isPresent()) {
            try {
                String logContent = gateway.jobLog(firstFailedJobId.get(), MAX_LOG_BYTES);
                saveFailureLog(prNumber, headSha, logContent);
            } catch (Exception e) {
                LOG.warn("failed to download CI failure log for run " + run.runId(), e);
            }
        }

        return Optional.of(ciRun);
    }

    /**
     * Writes the failure log to the designated staging path for the given PR and head SHA.
     */
    public void saveFailureLog(int prNumber, String headSha, String logContent) {
        Path logDir = config.home().resolve("logs").resolve("ci");
        try {
            Files.createDirectories(logDir);
            Path logFile = logDir.resolve("ci-failure-" + prNumber + "-" + headSha.substring(0, Math.min(8, headSha.length())) + ".log");
            Files.writeString(logFile, logContent);
        } catch (IOException e) {
            LOG.warn("failed to write CI failure log to disk", e);
        }
    }

    /**
     * Reads the cached failure log for a PR and head SHA, if present.
     */
    public Optional<String> readFailureLog(int prNumber, String headSha) {
        Path logFile = config.home().resolve("logs").resolve("ci")
                .resolve("ci-failure-" + prNumber + "-" + headSha.substring(0, Math.min(8, headSha.length())) + ".log");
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
