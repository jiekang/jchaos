package jchaos.release;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * The JSON value of {@code sync_state} key {@code release_bump:<tag>}: {@code {"state","bump_branch","bump_pr","base_sha"}}
 * (architecture 14.2). Absent values are omitted from the JSON.
 *
 * @param state      where the version-bump PR is
 * @param bumpBranch {@code release-prep/<version>} (or {@code ...-2} after a conflict)
 * @param bumpPr     the PR number, once opened
 * @param baseSha    the base branch tip the edit was computed on
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReleaseBumpRecord(
        @JsonProperty("state") BumpState state,
        @JsonProperty("bump_branch") String bumpBranch,
        @JsonProperty("bump_pr") Integer bumpPr,
        @JsonProperty("base_sha") String baseSha) {}
