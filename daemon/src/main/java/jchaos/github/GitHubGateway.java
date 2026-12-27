package jchaos.github;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The only code that holds {@code GITHUB_API_KEY} and talks to GitHub (architecture 3.2, 11). REST with timeouts,
 * conditional requests, rate-limit handling and pacing of content-creating calls (at most one issue or comment every
 * five seconds); authenticated {@code git push} with the token passed through {@code GIT_CONFIG_*} environment
 * variables, never an argument or a URL.
 *
 * <p><b>Stage mode.</b> Operations of category {@link GatewayOperation.Category#CODE} throw {@link StageModeException}
 * and record a {@code stage_blocked} event. {@code READ} and {@code LEDGER} operations are allowed in both modes.
 *
 * <p><b>Idempotence and intent.</b> Every write looks the object up by its deterministic name or marker first, records
 * an {@code intent} event, makes the call, and records {@code intent_done} ({@code jchaos.store.Intent}); the caller
 * does not. Creates return {@link Created}: {@code created} is false when an existing object was adopted.
 *
 * <p><b>Untrusted text.</b> Titles, bodies, comments and job logs are untrusted data. The Gateway never interprets
 * them beyond reading a marker ({@link Markers}).
 *
 * <p>Exceptions: {@link RateLimitedException} (back off until the reset time), {@link GitHubUnavailableException}
 * (outage), {@link RefNotAllowedException} (programming error), {@link StageModeException}.
 */
public interface GitHubGateway {

    // ---- reads

    /**
     * Issues labelled {@code backport}, open and closed, changed since {@code since}
     * ({@code GET /issues?labels=backport&state=all&since=}), with all pages.
     */
    Conditional<List<IssueSnapshot>> backportIssues(Optional<Instant> since, Optional<String> etag);

    Optional<IssueSnapshot> issue(int number);

    /** The issue (open or closed) whose body carries {@code marker}, oldest first if several. */
    Optional<IssueSnapshot> findIssueByMarker(Markers.Marker marker);

    /** The issue (open or closed) whose title equals {@code title}: the daily summary, the control issue. */
    Optional<IssueSnapshot> findIssueByTitle(String title);

    /** Open PRs whose head ref starts with {@code backport/}. */
    Conditional<List<PullSnapshot>> openBackportPulls(Optional<String> etag);

    Optional<PullSnapshot> pull(int number);

    /** The newest PR, open or closed, whose head is {@code branch}. */
    Optional<PullSnapshot> findPullByHead(String branch);

    List<ReviewSnapshot> reviews(int prNumber);

    /** {@code GET /actions/runs?head_sha=&event=push}. */
    Conditional<List<WorkflowRun>> workflowRuns(String headSha, Optional<String> etag);

    List<WorkflowJob> workflowJobs(long runId);

    /** The log of one job, cut to {@code maxBytes}. Untrusted. */
    String jobLog(long jobId, int maxBytes);

    /**
     * The whole log of one job, for the CI assessment evidence (architecture 8.3.1), which picks the failed tests out
     * of it. Untrusted. Empty if GitHub no longer has the log (404, 410).
     *
     * @throws GitHubUnavailableException for any other status than 200, 404 and 410
     */
    String jobLogFull(long jobId);

    /**
     * The last {@code maxBytes} of the log of one job (a cut that falls inside a UTF-8 character drops that partial
     * character), for the CI assessment evidence (architecture 8.3.1). Untrusted. Empty if GitHub no longer has the log
     * (404, 410).
     *
     * @throws GitHubUnavailableException for any other status than 200, 404 and 410
     */
    String jobLogTail(long jobId, int maxBytes);

    /**
     * The newest completed runs of the CI workflow ({@code ci.workflow}) on every branch, for {@code event=push}
     * ({@code GET /actions/workflows/{workflow}/runs?status=completed&event=push&per_page=}), newest first.
     *
     * @param limit at most this many runs, 1 to 100
     * @throws GitHubUnavailableException for any other status than 200
     */
    List<WorkflowRun> completedWorkflowRuns(int limit);

    /**
     * Compares two commits ({@code GET /compare/{base}...{head}}): how {@code head} stands to {@code base} and their
     * merge base. Empty if GitHub does not know one of the commits (404).
     *
     * @throws GitHubUnavailableException for any other status than 200 and 404
     */
    Optional<Comparison> compare(String base, String head);

    /** The head commit of a branch of {@code origin}. */
    Optional<String> remoteBranch(String name);

    /** The branches of {@code origin} whose name starts with {@code prefix}, with their head commits. */
    Map<String, String> remoteBranches(String prefix);

    /** The commit a tag of {@code origin} points at (peeled if annotated). */
    Optional<String> remoteTag(String name);

    /** The login of the token's account, for recognising the daemon's own reviews. */
    String authenticatedLogin();

    RateLimit rateLimit();

    /** The names of the repository's labels. */
    Set<String> labels();

    /**
     * The OAuth scopes reported in GitHub's {@code X-OAuth-Scopes} response header, or empty if absent (e.g. fine-grained
     * tokens). Always empty for a GitHub App, whose installation tokens carry no scopes.
     */
    Optional<String> tokenScopes();

    /**
     * App only: the permissions granted to the App's installation on the repository ({@code GET /repos/{slug}/installation}),
     * by name (for example {@code contents -> write}). Empty for a personal access token.
     */
    Optional<Map<String, String>> installationPermissions();

    /** App only: {@code all} or {@code selected}, the repositories the installation covers. Empty for a personal access token. */
    Optional<String> installationRepositorySelection();

    /** The current time according to GitHub's {@code Date} response header. */
    Instant serverTime();

    // ---- ledger writes (allowed in stage mode)

    /**
     * The issue carrying {@code marker}, created with {@code title}, {@code body} (the marker is appended) and
     * {@code labels} if there is none.
     */
    Created<IssueSnapshot> ensureIssue(
            OpContext ctx, Markers.Marker marker, String title, String body, Set<String> labels);

    /** The issue titled {@code title}, created if there is none: the daily summary and the control issue. */
    Created<IssueSnapshot> ensureIssueByTitle(OpContext ctx, String title, String body, Set<String> labels);

    IssueSnapshot updateIssue(OpContext ctx, int number, IssueUpdate update);

    /**
     * Posts {@code body} as a comment on an issue or PR unless a comment of this Gateway with {@code dedupeKey} is
     * there already. The Gateway appends a hidden line {@code <!-- jchaos:comment <key> -->} to find it again.
     *
     * @return the comment id
     */
    Created<Long> ensureComment(OpContext ctx, int number, String dedupeKey, String body);

    /**
     * Makes the system-owned labels ({@link Labels#isSystemOwned}) of an issue equal to {@code labels}. Other labels,
     * such as a label a human adds, are never added or removed.
     *
     * @throws IllegalArgumentException if {@code labels} holds a label that is not system-owned
     *                                  ({@link Labels#requireSystemOwned})
     */
    void setIssueLabels(OpContext ctx, int number, Set<String> labels);

    /**
     * Adds or removes the {@link Labels#JCHAOS_PAUSED} label on the control issue so that it shows the dispatch state.
     * Every other label of the issue stays as it is. Does nothing if the label is there (or absent) already.
     */
    void setControlPaused(OpContext ctx, int number, boolean paused);

    /** Creates the label if it is missing ({@code POST /labels}, "already exists" is success). */
    Created<String> ensureLabel(OpContext ctx, String name);

    // ---- code writes (refused in stage mode)

    /**
     * Pushes {@code sha} from the mirror to {@code refs/heads/<branch>}. Only {@code backport/*},
     * {@code release-prep/*} and {@code release/*} are allowed, never with force. {@code release/*} is create-only.
     *
     * @param allowFastForward whether an existing branch may be advanced to a descendant (the retrigger commit and
     *                         the fix pushes); otherwise the push only creates
     */
    PushResult pushBranch(OpContext ctx, String branch, String sha, boolean allowFastForward);

    /** Pushes the annotated tag {@code name} from the mirror. Create-only. Tags are never moved or deleted. */
    PushResult pushTag(OpContext ctx, String name);

    /** Deletes a {@code backport/*} or {@code release-prep/*} branch after merge or close. Idempotent. */
    void deleteBranch(OpContext ctx, String branch);

    /** The open PR of {@code head} into the base branch, created with the marker appended to {@code body} if absent. */
    Created<PullSnapshot> ensurePull(
            OpContext ctx, Markers.Marker marker, String head, String title, String body);

    PullSnapshot updatePull(OpContext ctx, int number, Optional<String> title, Optional<String> body);

    /** Comments {@code reason} and closes the PR. Idempotent. */
    void closePull(OpContext ctx, int number, String reason);

    /**
     * Makes the system-owned labels ({@code review:approved}, {@code cpu-security}) of a PR equal to {@code labels}.
     * Other labels are never added or removed.
     *
     * @throws IllegalArgumentException if {@code labels} holds a label that is not system-owned
     *                                  ({@link Labels#requireSystemOwned})
     */
    void setPullLabels(OpContext ctx, int number, Set<String> labels);

    /**
     * Posts the findings as a PR review against {@code headSha}, unless the daemon's own review for that head exists
     * already. The daemon always passes {@link ReviewEvent#COMMENT}: GitHub does not let an author approve or request
     * changes on their own PR, and the verdict lives in the daemon (G1, with the {@code review:approved} label). The
     * other events are for a second reviewer identity, should one be added (see {@link ReviewEvent}).
     */
    Created<ReviewSnapshot> postReview(OpContext ctx, int prNumber, String headSha, ReviewEvent event, String body);

    /**
     * Squash-merges the PR if its head is still {@code expectedHeadSha} (G5), with a commit title and message built
     * by the daemon (architecture 8.3).
     */
    MergeResult mergePull(
            OpContext ctx, int number, String expectedHeadSha, String commitTitle, String commitMessage);

    /** {@code PUT /pulls/{n}/update-branch} with {@code expected_head_sha}: the merge-train sync (T7). */
    UpdateBranchResult updateBranch(OpContext ctx, int number, String expectedHeadSha);

    /**
     * {@code POST /actions/runs/{runId}/rerun-failed-jobs}: runs the failed jobs of a completed CI run again, and the
     * jobs that depend on them, instead of the whole run. The run keeps its id and the head commit does not change.
     * Needs the Actions write permission of the token.
     */
    RerunResult rerunFailedJobs(OpContext ctx, long runId);
}
