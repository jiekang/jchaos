package jchaos.result;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import jchaos.model.JobKind;

/**
 * The content of {@code /workspace/job/job.json} (schema {@code jchaos.job.v1}, architecture 14.3). The daemon builds one per
 * agent job, validates the JSON with {@link JobContract#validateJob} and only then starts the container.
 *
 * @param jobId             the job's ULID
 * @param kind              {@code triage}, {@code author}, {@code review} or {@code fix} (never {@code release})
 * @param bugId             {@code JDK-<7 or more digits>}
 * @param attempt           1-based attempt number
 * @param buildJobs         {@code make JOBS=}
 * @param timeoutMin        the wall-clock limit in minutes
 * @param upstreamCommit    the upstream commit, 40 hex characters
 * @param branch            author, fix, review
 * @param baseSha           author, fix, review
 * @param headSha           fix, review
 * @param prNumber          fix, review
 * @param testTargets       review: {@code tests.targets} of the latest author or fix result
 * @param ciRetriggersLeft  fix: how many CI retriggers remain, 0 makes {@code CI_UNRELATED} unavailable
 * @param feedback          fix: the feedback files under {@code /workspace/job}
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
        Optional<List<Feedback>> feedback) {

    public static final String SCHEMA = "jchaos.job.v1";

    private static final ObjectMapper JSON = new ObjectMapper();

    /** One feedback file: {@code source} is {@code review}, {@code ci} or {@code conflict}. */
    public record Feedback(String source, String file) {}

    public JobInput {
        testTargets = testTargets.map(List::copyOf);
        feedback = feedback.map(List::copyOf);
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
                Optional.empty());
    }

    public JobInput withBranch(String branch, String baseSha) {
        return new JobInput(jobId, kind, bugId, attempt, buildJobs, timeoutMin, upstreamCommit, Optional.of(branch),
                Optional.of(baseSha), headSha, prNumber, testTargets, ciRetriggersLeft, feedback);
    }

    public JobInput withPr(String headSha, int prNumber) {
        return new JobInput(jobId, kind, bugId, attempt, buildJobs, timeoutMin, upstreamCommit, branch, baseSha,
                Optional.of(headSha), OptionalInt.of(prNumber), testTargets, ciRetriggersLeft, feedback);
    }

    public JobInput withTestTargets(List<String> targets) {
        return new JobInput(jobId, kind, bugId, attempt, buildJobs, timeoutMin, upstreamCommit, branch, baseSha,
                headSha, prNumber, Optional.of(targets), ciRetriggersLeft, feedback);
    }

    public JobInput withFix(int ciRetriggersLeft, List<Feedback> feedback) {
        return new JobInput(jobId, kind, bugId, attempt, buildJobs, timeoutMin, upstreamCommit, branch, baseSha,
                headSha, prNumber, testTargets, OptionalInt.of(ciRetriggersLeft), Optional.of(feedback));
    }

    /** The JSON text of the file, with the keys of the schema. Not validated: see {@link JobContract#validateJob}. */
    public String toJson() {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("schema", SCHEMA);
        json.put("job_id", jobId);
        json.put("kind", kind.wire());
        json.put("bug_id", bugId);
        json.put("attempt", attempt);
        json.put("build_jobs", buildJobs);
        json.put("timeout_min", timeoutMin);
        json.put("upstream_commit", upstreamCommit);
        branch.ifPresent(v -> json.put("branch", v));
        baseSha.ifPresent(v -> json.put("base_sha", v));
        headSha.ifPresent(v -> json.put("head_sha", v));
        prNumber.ifPresent(v -> json.put("pr_number", v));
        testTargets.ifPresent(v -> json.put("test_targets", v));
        ciRetriggersLeft.ifPresent(v -> json.put("ci_retriggers_left", v));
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
