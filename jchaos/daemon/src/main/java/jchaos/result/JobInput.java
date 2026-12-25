package jchaos.result;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import jchaos.git.GitIdentity;
import jchaos.model.JobKind;

/**
 * The content of {@code /workspace/job/job.json} (schema {@code jchaos.job.v1}, architecture 14.3). The daemon builds one per
 * agent job, validates the JSON with {@link JobContract#validateJob} and only then starts the container.
 *
 * @param jobId             the job's ULID
 * @param kind              {@code triage}, {@code author}, {@code review}, {@code fix} or {@code ci-assess} (never {@code release})
 * @param bugId             {@code JDK-<7 or more digits>}
 * @param attempt           1-based attempt number
 * @param buildJobs         {@code make JOBS=}, and the CPUs of the container. {@code ci-assess} runs no build, so its
 *                          {@code job.json} has no {@code build_jobs}
 * @param timeoutMin        the wall-clock limit in minutes
 * @param upstreamCommit    the upstream commit, 40 hex characters
 * @param branch            author, fix, review, ci-assess
 * @param baseSha           author, fix, review, ci-assess
 * @param headSha           fix, review, ci-assess (the approved PR head)
 * @param prNumber          fix, review, ci-assess
 * @param testTargets       review: {@code tests.targets} of the latest author or fix result
 * @param ciRetriggersLeft  fix: how many CI retriggers remain, 0 makes {@code CI_UNRELATED} unavailable
 * @param feedback          fix, ci-assess: the feedback files under {@code /workspace/job}
 * @param ciRunId           ci-assess: the GitHub Actions run that is assessed
 * @param gitIdentity       the identity the agent commits as ({@code git_identity}). Absent means {@link GitIdentity#DEFAULT}
 */
public record JobInput(
        String jobId,
        JobKind kind,
        String bugId,
        int attempt,
        int buildJobs,
        int timeoutMin,
        String upstreamCommit,
        Optional<String> branch,
        Optional<String> baseSha,
        Optional<String> headSha,
        OptionalInt prNumber,
        Optional<List<String>> testTargets,
        OptionalInt ciRetriggersLeft,
        Optional<List<Feedback>> feedback,
        OptionalLong ciRunId,
        Optional<GitIdentity> gitIdentity) {

    public static final String SCHEMA = "jchaos.job.v1";

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * One feedback file: {@code source} is {@code review}, {@code ci}, {@code conflict} or {@code ci-assessment} (the
     * untrusted output of a {@code ci-assess} job, {@code ci-assessment.md}).
     */
    public record Feedback(String source, String file) {}

    public JobInput {
        testTargets = testTargets.map(List::copyOf);
        feedback = feedback.map(List::copyOf);
    }

    /** A job input without {@code git_identity}. */
    public JobInput(
            String jobId,
            JobKind kind,
            String bugId,
            int attempt,
            int buildJobs,
            int timeoutMin,
            String upstreamCommit,
            Optional<String> branch,
            Optional<String> baseSha,
            Optional<String> headSha,
            OptionalInt prNumber,
            Optional<List<String>> testTargets,
            OptionalInt ciRetriggersLeft,
            Optional<List<Feedback>> feedback,
            OptionalLong ciRunId) {
        this(jobId, kind, bugId, attempt, buildJobs, timeoutMin, upstreamCommit, branch, baseSha, headSha, prNumber,
                testTargets, ciRetriggersLeft, feedback, ciRunId, Optional.empty());
    }

    /** A job input for every kind but {@code ci-assess}: no {@code ci_run_id}. */
    public JobInput(
            String jobId,
            JobKind kind,
            String bugId,
            int attempt,
            int buildJobs,
            int timeoutMin,
            String upstreamCommit,
            Optional<String> branch,
            Optional<String> baseSha,
            Optional<String> headSha,
            OptionalInt prNumber,
            Optional<List<String>> testTargets,
            OptionalInt ciRetriggersLeft,
            Optional<List<Feedback>> feedback) {
        this(jobId, kind, bugId, attempt, buildJobs, timeoutMin, upstreamCommit, branch, baseSha, headSha, prNumber,
                testTargets, ciRetriggersLeft, feedback, OptionalLong.empty());
    }

    /** A job input with only the required fields. */
    public static JobInput of(
            String jobId, JobKind kind, String bugId, int attempt, int buildJobs, int timeoutMin, String upstreamCommit) {
        return new JobInput(
                jobId,
                kind,
                bugId,
                attempt,
                buildJobs,
                timeoutMin,
                upstreamCommit,
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                OptionalInt.empty(),
                Optional.empty(),
                OptionalInt.empty(),
                Optional.empty(),
                OptionalLong.empty());
    }

    public JobInput withBranch(String branch, String baseSha) {
        return new JobInput(jobId, kind, bugId, attempt, buildJobs, timeoutMin, upstreamCommit, Optional.of(branch),
                Optional.of(baseSha), headSha, prNumber, testTargets, ciRetriggersLeft, feedback, ciRunId, gitIdentity);
    }

    public JobInput withPr(String headSha, int prNumber) {
        return new JobInput(jobId, kind, bugId, attempt, buildJobs, timeoutMin, upstreamCommit, branch, baseSha,
                Optional.of(headSha), OptionalInt.of(prNumber), testTargets, ciRetriggersLeft, feedback, ciRunId, gitIdentity);
    }

    public JobInput withTestTargets(List<String> targets) {
        return new JobInput(jobId, kind, bugId, attempt, buildJobs, timeoutMin, upstreamCommit, branch, baseSha,
                headSha, prNumber, Optional.of(targets), ciRetriggersLeft, feedback, ciRunId, gitIdentity);
    }

    public JobInput withFix(int ciRetriggersLeft, List<Feedback> feedback) {
        return new JobInput(jobId, kind, bugId, attempt, buildJobs, timeoutMin, upstreamCommit, branch, baseSha,
                headSha, prNumber, testTargets, OptionalInt.of(ciRetriggersLeft), Optional.of(feedback), ciRunId, gitIdentity);
    }

    /** A {@code ci-assess} input: the run that is assessed and the evidence files of the job directory. */
    public JobInput withCiRun(long ciRunId, List<Feedback> feedback) {
        return new JobInput(jobId, kind, bugId, attempt, buildJobs, timeoutMin, upstreamCommit, branch, baseSha,
                headSha, prNumber, testTargets, ciRetriggersLeft, Optional.of(feedback), OptionalLong.of(ciRunId), gitIdentity);
    }

    /** The identity the agent commits as, which the daemon resolved for this job. */
    public JobInput withGitIdentity(GitIdentity identity) {
        return new JobInput(jobId, kind, bugId, attempt, buildJobs, timeoutMin, upstreamCommit, branch, baseSha,
                headSha, prNumber, testTargets, ciRetriggersLeft, feedback, ciRunId, Optional.of(identity));
    }

    /** The identity the agent commits as: {@code git_identity}, or {@link GitIdentity#DEFAULT} if the input names none. */
    public GitIdentity effectiveGitIdentity() {
        return gitIdentity.orElse(GitIdentity.DEFAULT);
    }

    /** The JSON text of the file, with the keys of the schema. Not validated: see {@link JobContract#validateJob}. */
    public String toJson() {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("schema", SCHEMA);
        json.put("job_id", jobId);
        json.put("kind", kind.wire());
        json.put("bug_id", bugId);
        json.put("attempt", attempt);
        if (kind != JobKind.CI_ASSESS) {
            json.put("build_jobs", buildJobs);
        }
        json.put("timeout_min", timeoutMin);
        json.put("upstream_commit", upstreamCommit);
        branch.ifPresent(v -> json.put("branch", v));
        baseSha.ifPresent(v -> json.put("base_sha", v));
        headSha.ifPresent(v -> json.put("head_sha", v));
        prNumber.ifPresent(v -> json.put("pr_number", v));
        testTargets.ifPresent(v -> json.put("test_targets", v));
        ciRetriggersLeft.ifPresent(v -> json.put("ci_retriggers_left", v));
        ciRunId.ifPresent(v -> json.put("ci_run_id", v));
        gitIdentity.ifPresent(v -> {
            Map<String, String> identity = new LinkedHashMap<>();
            identity.put("name", v.name());
            identity.put("email", v.email());
            json.put("git_identity", identity);
        });
        feedback.ifPresent(items -> {
            List<Map<String, String>> list = new ArrayList<>();
            for (Feedback item : items) {
                Map<String, String> entry = new LinkedHashMap<>();
                entry.put("source", item.source());
                entry.put("file", item.file());
                list.add(entry);
            }
            json.put("feedback", list);
        });
        try {
            return JSON.writeValueAsString(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("job input is not serialisable", e);
        }
    }
}
