package jchaos.release;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * The JSON value of {@code sync_state} key {@code release:<tag>}:
 * {@code {"state","release_branch","base_sha","ci_run_id","tag","reason"}} (architecture 14.2). Absent values are
 * omitted from the JSON.
 *
 * @param state         where the release is
 * @param releaseBranch {@code release/<tag>-<short-sha>}, absent for {@code missed}
 * @param baseSha       the base branch commit the release branch points at
 * @param ciRunId       the GitHub Actions run of the release branch head, once found
 * @param tag           the created tag name, once {@code tagged}
 * @param reason        the failure reason code for {@code verification_failed}, for example {@code CI_FAILED}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReleaseRecord(
        @JsonProperty("state") ReleaseState state,
        @JsonProperty("release_branch") String releaseBranch,
        @JsonProperty("base_sha") String baseSha,
        @JsonProperty("ci_run_id") Long ciRunId,
        @JsonProperty("tag") String tag,
        @JsonProperty("reason") String reason) {}
