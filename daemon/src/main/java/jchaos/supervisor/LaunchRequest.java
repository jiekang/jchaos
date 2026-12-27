package jchaos.supervisor;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import jchaos.git.WorktreeBase;
import jchaos.result.JobInput;

/**
 * What the dispatcher decided for one launch (architecture 5.3, 7.2): the {@code job.json} content, where the
 * workspace starts, the extra files for {@code /workspace/job}, and, for a {@code release} job, the version to verify.
 *
 * @param input   the job input ({@code release} jobs write no {@code job.json}, the input only carries the ids)
 * @param base    where the workspace starts: the {@code master} tip, the PR branch, or the release branch head
 * @param files   the feedback files of {@code job.json} ({@code review-<id>.md}, {@code ci-failure.log},
 *                {@code ci-run.json}, {@code ci-history.json}, {@code ci-assessment.md}, {@code conflict.txt}), by name, written to
 *                {@code /workspace/job} before the container starts. For a {@code ci-assess} job the three CI files
 *                are {@code CiEvidenceStore.launchFiles}, a copy of the daemon-private evidence
 * @param release {@code release} only
 */
public record LaunchRequest(JobInput input, WorktreeBase base, Map<String, String> files, Optional<ReleaseVersion> release) {

    /** {@code RELEASE_VERSION} and {@code RELEASE_DATE} of {@code release.sh}. */
    public record ReleaseVersion(String version, String date) {

        private static final Pattern VERSION = Pattern.compile("11\\.0\\.[0-9]+");
        private static final Pattern DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");

        public ReleaseVersion {
            if (!VERSION.matcher(version).matches() || !DATE.matcher(date).matches()) {
                throw new IllegalArgumentException("not a release version or date");
            }
        }
    }

    static final Pattern FILE_NAME = Pattern.compile("review-[A-Za-z0-9_-]{1,64}\\.md|ci-failure\\.log|ci-run\\.json|ci-history\\.json|ci-assessment\\.md|conflict\\.txt");
    static final int MAX_FILE_BYTES = 1 << 20;

    public LaunchRequest {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(base, "base");
        files = Map.copyOf(files);
        files.forEach((name, content) -> {
            if (!FILE_NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("not a feedback file name");
            }
            if (content.length() > MAX_FILE_BYTES) {
                throw new IllegalArgumentException("a feedback file is too large");
            }
        });
        if (input.kind() == jchaos.model.JobKind.RELEASE != release.isPresent()) {
            throw new IllegalArgumentException("release parameters go with the release kind, and only with it");
        }
    }

    /** A request for an agent kind with no feedback files. */
    public static LaunchRequest agent(JobInput input, WorktreeBase base) {
        return new LaunchRequest(input, base, Map.of(), Optional.empty());
    }
}
