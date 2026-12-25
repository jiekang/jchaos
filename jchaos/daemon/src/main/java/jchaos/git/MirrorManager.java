package jchaos.git;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The bare mirror and its worktrees (architecture 9). Everything that touches the repository on the host goes through
 * here, and it runs {@code git} only through {@link ProcessRunner}. Operations that mutate {@code mirror.git}
 * ({@code fetch}, {@code worktree add/remove/prune}, {@code fsck}, ref and object creation) hold one in-process lock;
 * read-only operations do not. Every call has a timeout.
 *
 * <p>The mirror holds two ref namespaces: {@code origin} heads and tags as usual, and {@code openjdk/jdk} branches in
 * {@code refs/remotes/upstream-jdk/}. Upstream tags are never fetched. Nothing in this interface pushes: pushing is
 * {@code GitHubGateway}'s job, which takes a commit made here.
 *
 * <p>Commits and tags made here use the daemon's {@link GitIdentity}: {@code jchaos <jchaos@users.noreply.github.com>}
 * in PAT mode and {@code <slug>[bot] <<id>+<slug>[bot]@users.noreply.github.com>} in GitHub App mode (see
 * {@link GitIdentityProvider}).
 */
public interface MirrorManager {

    /** The ref of the upstream master tip in the mirror. */
    String UPSTREAM_MASTER = "refs/remotes/upstream-jdk/master";

    // ---- mirror lifecycle

    /** Creates {@code mirror.git} with both remotes and refspecs if it does not exist. Idempotent. */
    void ensureMirror();

    /** Fetches {@code origin} heads and tags. */
    void fetchOrigin();

    /** Fetches the {@code openjdk/jdk} branches with {@code --no-tags}. */
    void fetchUpstream();

    /** Removes stale locks, prunes worktrees, runs {@code git fsck}, and re-clones a corrupt mirror. */
    RepairReport repair();

    /** Free bytes on the file system that holds {@code $JCHAOS_HOME}: the disk guard primitive. */
    long freeBytes();

    /**
     * {@code git gc --prune=30.days.ago} on the mirror, under the mirror lock: the last step of the disk guard
     * (architecture 9). The caller makes sure that no job is {@code RUNNING}.
     */
    void gc();

    // ---- reading

    /** The ref of the {@code origin} tip of the base branch ({@code repo.base-branch}) in the mirror. */
    String originBase();

    /** The commit a ref or a (possibly abbreviated) sha names, or empty. */
    Optional<String> resolve(String ref);

    /** Whether the object exists in the mirror. */
    boolean exists(String sha);

    /** Whether {@code ancestor} is an ancestor of, or equal to, {@code descendant}. */
    boolean isAncestor(String ancestor, String descendant);

    /**
     * The first-parent commits of {@code until} that are not reachable from {@code since}, oldest first
     * ({@code git rev-list --first-parent --reverse since..until}). With an empty {@code since} the range is
     * everything.
     */
    List<UpstreamCommit> commitsBetween(Optional<String> since, String until);

    /** The first-parent commits of {@code until} committed at or after {@code since}, oldest first: the first scan. */
    List<UpstreamCommit> commitsSince(Instant since, String until);

    /**
     * The upstream commit whose subject starts with {@code <bugId>:}, oldest match: the prerequisite fallback of
     * architecture 5.3.1 ({@code git log --grep='^<id>:'}). The bug id is digits only and is validated before use.
     */
    Optional<UpstreamCommit> findUpstreamCommitByBug(String bugId);

    /** Whether a commit with subject {@code <bugId>:} is on {@code ref}, for example already on the base branch. */
    boolean bugOnBase(String bugId, String ref);

    /** The content of {@code path} at {@code ref}, or empty if it does not exist. */
    Optional<String> showFile(String ref, String path);

    /** The paths a commit changes. */
    List<String> changedPaths(String sha);

    /** The paths changed between {@code base} and {@code head} ({@code git diff --name-only base..head}). */
    List<String> changedPaths(String base, String head);

    /**
     * The lines added between {@code base} and {@code head}, without the leading {@code +}: the input of the
     * "no credential-looking content" check of architecture 8.2.
     */
    List<String> addedLines(String base, String head);

    /** The parents of a commit, first parent first: tells an update-branch merge commit from a plain commit (8.3). */
    List<String> parents(String sha);

    /** Whether a commit has the same tree as its first parent: tells a retrigger commit from a real change (8.3). */
    boolean isEmptyCommit(String sha);

    /** The subject (first message line) of a commit, or empty if it does not exist: the check of architecture 5.3.1. */
    Optional<String> subject(String sha);

    /**
     * G2: whether {@code headSha} merges onto {@code baseRef} without conflict, tested in a scratch worktree that is
     * removed before the call returns.
     */
    boolean checkCleanMerge(String headSha, String baseRef);

    // ---- creating objects

    /** Creates a commit with the same tree as {@code parentSha} and returns its sha: the CI retrigger commit. */
    String createEmptyCommit(String parentSha, String message);

    /**
     * Creates a commit on top of {@code parentSha} that replaces the content of the given files, and returns its sha:
     * the version-bump edit. Paths are relative to the repository root.
     */
    String createFileEditCommit(String parentSha, Map<String, String> newContents, String message);

    /** Creates an annotated tag object pointing at {@code targetSha} and the ref {@code refs/tags/<name>}. */
    void createAnnotatedTag(String name, String targetSha, String message);

    /** Deletes the local branch {@code refs/heads/<name>}: recovery step 5 (3.4.3). Idempotent. */
    void deleteLocalBranch(String name);

    // ---- worktrees

    /** Fetches {@code origin}, then creates {@code worktrees/<job_id>} at {@code base}. Replaces a leftover directory. */
    Worktree createWorktree(String jobId, WorktreeBase base);

    /** Removes the worktree and its administrative entry. Idempotent. */
    void removeWorktree(String jobId);

    /** The job ids that have a directory under {@code worktrees/}. */
    List<String> listWorktrees();
}
