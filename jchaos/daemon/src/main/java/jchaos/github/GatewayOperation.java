package jchaos.github;

/**
 * Every operation of {@link GitHubGateway}, with its category. Stage mode (architecture 3.5.4) allows {@link #READ} and
 * {@link #LEDGER}, and refuses {@link #CODE} with a {@link StageModeException} and a {@code stage_blocked} event.
 */
public enum GatewayOperation {
    // Reads
    LIST_ISSUES(Category.READ),
    GET_ISSUE(Category.READ),
    FIND_ISSUE_BY_MARKER(Category.READ),
    FIND_ISSUE_BY_TITLE(Category.READ),
    LIST_PULLS(Category.READ),
    GET_PULL(Category.READ),
    FIND_PULL_BY_HEAD(Category.READ),
    LIST_REVIEWS(Category.READ),
    LIST_WORKFLOW_RUNS(Category.READ),
    LIST_WORKFLOW_JOBS(Category.READ),
    GET_JOB_LOG(Category.READ),
    LIST_COMPLETED_RUNS(Category.READ),
    COMPARE_COMMITS(Category.READ),
    GET_REMOTE_BRANCH(Category.READ),
    LIST_REMOTE_BRANCHES(Category.READ),
    GET_REMOTE_TAG(Category.READ),
    GET_AUTHENTICATED_LOGIN(Category.READ),
    GET_RATE_LIMIT(Category.READ),
    LIST_LABELS(Category.READ),
    GET_TOKEN_SCOPES(Category.READ),
    GET_SERVER_TIME(Category.READ),

    // Ledger writes: issues, comments and issue labels
    ENSURE_ISSUE(Category.LEDGER),
    UPDATE_ISSUE(Category.LEDGER),
    ENSURE_COMMENT(Category.LEDGER),
    SET_ISSUE_LABELS(Category.LEDGER),
    ENSURE_LABEL(Category.LEDGER),

    // Code writes: refs, pull requests, reviews, merges, CI re-runs
    PUSH_BRANCH(Category.CODE),
    PUSH_TAG(Category.CODE),
    DELETE_BRANCH(Category.CODE),
    ENSURE_PULL(Category.CODE),
    UPDATE_PULL(Category.CODE),
    CLOSE_PULL(Category.CODE),
    SET_PULL_LABELS(Category.CODE),
    POST_REVIEW(Category.CODE),
    MERGE_PULL(Category.CODE),
    UPDATE_BRANCH(Category.CODE),
    RERUN_FAILED_JOBS(Category.CODE);

    /** What an operation touches. */
    public enum Category {
        READ,
        LEDGER,
        CODE
    }

    private final Category category;

    GatewayOperation(Category category) {
        this.category = category;
    }

    public Category category() {
        return category;
    }

    /** Whether the operation changes anything on GitHub. */
    public boolean isWrite() {
        return category != Category.READ;
    }
}
