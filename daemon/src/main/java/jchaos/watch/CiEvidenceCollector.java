package jchaos.watch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import jchaos.config.JchaosConfig;
import jchaos.github.Comparison;
import jchaos.github.GitHubGateway;
import jchaos.github.GitHubUnavailableException;
import jchaos.github.RefAllowlist;
import jchaos.github.WorkflowJob;
import jchaos.github.WorkflowRun;
import jchaos.store.CiRun;

/**
 * Reads the evidence for a CI assessment from GitHub (architecture 8.3.1, 14.3) and renders the three files. It
 * writes nothing: {@link CiEvidenceStore} keeps the files. Every GitHub read goes through {@link GitHubGateway}, and a
 * GitHub error fails the whole collection, so a half-collected set is never kept (the next watch cycle tries again).
 *
 * <p><b>Failed-job logs</b> ({@code ci-failure.log}): the log of each failed job cut by {@link CiLogExcerpt} to at most
 * {@link CiFailureLog#MAX_JOB_BYTES} bytes each (the failed jtreg tests with their output, and the end of the log), for the
 * first {@code min(ci.waiver.max-failed-jobs, 5)} failed
 * jobs. More failed jobs than {@code ci.waiver.max-failed-jobs} is refused by W4 anyway, and the cap of 5 keeps the
 * file under the 1 MiB limit of a feedback file.
 *
 * <p><b>History</b> ({@code ci-history.json}): the same-named job conclusions of the last
 * {@code ci.history-runs} completed runs of the workflow on other {@code backport/*}, {@code release-prep/*} and
 * {@code release/*} refs whose heads do not contain the PR's commits. A run head contains a PR commit when the
 * merge base of the PR head and that head is not an ancestor of the base branch tip. A run whose commits GitHub
 * cannot compare is left out.
 */
@ApplicationScoped
public class CiEvidenceCollector {

    /** The most failed jobs whose logs go into {@code ci-failure.log}. */
    static final int MAX_LOGGED_JOBS = 5;
    /** The completed runs read for the history: the newest of the workflow, of every branch. */
    static final int RUNS_LISTED = 100;
    /** How many history runs are compared per wanted run, at most (the others are on the PR's own ref or contain it). */
    static final int EXAMINE_FACTOR = 3;

    private final GitHubGateway gateway;
    private final JchaosConfig config;
    private final ObjectMapper json = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    @Inject
    public CiEvidenceCollector(GitHubGateway gateway, JchaosConfig config) {
        this.gateway = gateway;
        this.config = config;
    }

    /** The failed job names of {@code ci_runs.failed_jobs_json}, empty if there are none or it cannot be read. */
    public static List<String> failedJobs(CiRun run) {
        if (run.failedJobsJson().isEmpty()) {
            return List.of();
        }
        try {
            return List.of(new ObjectMapper().readValue(run.failedJobsJson().get(), String[].class));
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }

    /**
     * Collects the evidence of a completed run with failed jobs.
     *
     * @param run     the {@code ci_runs} row: PR, head SHA, run id and failed jobs
     * @param branch  the PR branch, excluded from the history
     * @param baseSha the {@code base_sha} to record in {@code ci-run.json}, if known
     * @throws IllegalArgumentException    if the run has no run id or no failed job
     * @throws GitHubUnavailableException  if GitHub cannot be read, or does not list a failed job of the run
     */
    public CiEvidence collect(CiRun run, String branch, Optional<String> baseSha) {
        OptionalLong runId = run.runId();
        List<String> failed = failedJobs(run);
        if (runId.isEmpty() || failed.isEmpty()) {
            throw new IllegalArgumentException("the run has no run id or no failed job");
        }
        List<WorkflowJob> jobs = gateway.workflowJobs(runId.getAsLong());
        Map<String, WorkflowJob> byName = new LinkedHashMap<>();
        jobs.forEach(job -> byName.putIfAbsent(job.name(), job));
        for (String name : failed) {
            if (!byName.containsKey(name)) {
                throw new GitHubUnavailableException("GitHub does not list the failed job of the run", null);
            }
        }

        int logged = Math.min(config.ci().waiver().maxFailedJobs(), MAX_LOGGED_JOBS);
        List<CiFailureLog.Section> sections = new ArrayList<>();
        for (String name : failed.stream().limit(logged).toList()) {
            WorkflowJob job = byName.get(name);
            sections.add(new CiFailureLog.Section(
                    name,
                    job.conclusion().orElse("none"),
                    CiLogExcerpt.excerpt(gateway.jobLogFull(job.jobId()), CiFailureLog.MAX_JOB_BYTES)));
        }
        String failureLog = CiFailureLog.render(
                run.prNumber(),
                run.headSha(),
                runId.getAsLong(),
                run.conclusion().orElse("failure"),
                sections,
                failed.stream().skip(logged).toList());

        return new CiEvidence(failureLog, runJson(run, baseSha.or(run::baseSha), jobs), historyJson(run, branch, failed));
    }

    // ---- ci-run.json

    private String runJson(CiRun run, Optional<String> baseSha, List<WorkflowJob> jobs) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("run_id", run.runId().getAsLong());
        root.put("pr_number", run.prNumber());
        root.put("head_sha", run.headSha());
        root.put("base_sha", baseSha.orElse(null));
        root.put("status", run.status().orElse(null));
        root.put("conclusion", run.conclusion().orElse(null));
        List<Map<String, Object>> list = new ArrayList<>();
        for (WorkflowJob job : jobs) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", job.name());
            entry.put("status", job.status());
            entry.put("conclusion", job.conclusion().orElse(null));
            list.add(entry);
        }
        root.put("jobs", list);
        return write(root);
    }

    // ---- ci-history.json

    private String historyJson(CiRun run, String branch, List<String> failed) {
        int wanted = config.ci().historyRuns();
        List<WorkflowRun> runs = historyRuns(run, branch, wanted);

        Map<String, List<Map<String, Object>>> byJob = new LinkedHashMap<>();
        failed.forEach(name -> byJob.put(name, new ArrayList<>()));
        for (WorkflowRun other : runs) {
            for (WorkflowJob job : gateway.workflowJobs(other.runId())) {
                List<Map<String, Object>> entries = byJob.get(job.name());
                if (entries != null) {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("run_id", other.runId());
                    entry.put("ref", other.headBranch());
                    entry.put("head_sha", other.headSha());
                    entry.put("conclusion", job.conclusion().orElse(null));
                    entries.add(entry);
                }
            }
        }

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("run_id", run.runId().getAsLong());
        root.put("pr_number", run.prNumber());
        root.put("head_sha", run.headSha());
        root.put("history_runs", wanted);
        root.put("runs_considered", runs.size());
        List<Map<String, Object>> jobs = new ArrayList<>();
        byJob.forEach((name, entries) -> {
            Map<String, Object> job = new LinkedHashMap<>();
            job.put("job", name);
            job.put("runs", entries);
            jobs.add(job);
        });
        root.put("jobs", jobs);
        return write(root);
    }

    /** The newest completed runs on other refs whose heads do not contain a commit of the PR, at most {@code wanted}. */
    private List<WorkflowRun> historyRuns(CiRun run, String branch, int wanted) {
        Optional<String> baseTip = gateway.remoteBranch(config.repo().baseBranch());
        if (baseTip.isEmpty()) {
            return List.of();
        }
        List<WorkflowRun> candidates = gateway.completedWorkflowRuns(RUNS_LISTED).stream()
                .filter(WorkflowRun::completed)
                .filter(other -> other.runId() != run.runId().getAsLong())
                .filter(other -> !other.headSha().equals(run.headSha()))
                .filter(other -> otherRef(other.headBranch(), branch))
                .limit((long) wanted * EXAMINE_FACTOR)
                .toList();

        Map<String, Boolean> mergeBaseInBase = new HashMap<>();
        List<WorkflowRun> chosen = new ArrayList<>();
        for (WorkflowRun other : candidates) {
            if (chosen.size() >= wanted) {
                break;
            }
            Optional<String> mergeBase = gateway.compare(run.headSha(), other.headSha()).flatMap(Comparison::mergeBaseSha);
            if (mergeBase.isEmpty()) {
                continue; // GitHub cannot compare the two: not proven free of the PR's commits
            }
            Boolean inBase = mergeBaseInBase.get(mergeBase.get());
            if (inBase == null) {
                Optional<Comparison> comparison = gateway.compare(baseTip.get(), mergeBase.get());
                inBase = comparison.map(c -> "behind".equals(c.status()) || "identical".equals(c.status())).orElse(false);
                mergeBaseInBase.put(mergeBase.get(), inBase);
            }
            if (inBase) {
                chosen.add(other);
            }
        }
        return chosen;
    }

    private boolean otherRef(String ref, String branch) {
        if (ref.equals(branch)) {
            return false;
        }
        return ref.startsWith(RefAllowlist.BACKPORT_PREFIX)
                || ref.startsWith(RefAllowlist.RELEASE_PREP_PREFIX)
                || ref.startsWith(RefAllowlist.RELEASE_PREFIX)
                || ref.startsWith(config.repo().releaseBranchPrefix());
    }

    private String write(Map<String, Object> root) {
        try {
            return json.writeValueAsString(root) + "\n";
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot render the evidence", e);
        }
    }
}
