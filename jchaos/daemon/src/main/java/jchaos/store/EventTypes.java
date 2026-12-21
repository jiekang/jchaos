package jchaos.store;

/**
 * The {@code events.type} catalogue (architecture 14.5). Types are lower-case snake_case. The catalogue only grows: a
 * type is never renamed or reused. {@code EventCatalogueTest} checks this class against the table in the document, in
 * both directions.
 */
public final class EventTypes {

    private EventTypes() {}

    // Daemon
    public static final String DAEMON_STARTED = "daemon_started";
    public static final String DAEMON_STOPPED = "daemon_stopped";
    public static final String REBOOT_DETECTED = "reboot_detected";
    public static final String RECOVERY_PASS = "recovery_pass";
    public static final String MODE_CHANGED = "mode_changed";
    public static final String DB_REBUILT = "db_rebuilt";
    public static final String BACKUP_DONE = "backup_done";
    public static final String DISK_GUARD = "disk_guard";

    // Commands
    public static final String COMMAND_APPLIED = "command_applied";
    public static final String COMMAND_REJECTED = "command_rejected";
    public static final String PAUSED = "paused";
    public static final String RESUMED = "resumed";

    // Scan
    public static final String SCAN_STARTED = "scan_started";
    public static final String SCAN_COMPLETED = "scan_completed";
    public static final String DUPLICATE_BUG_COMMIT = "duplicate_bug_commit";

    // Candidate
    public static final String CANDIDATE_CREATED = "candidate_created";
    public static final String STATUS_CHANGED = "status_changed";
    public static final String TRIAGE_VERDICT = "triage_verdict";
    public static final String PREREQUISITE_ADDED = "prerequisite_added";
    public static final String PREREQUISITE_UNRESOLVED = "prerequisite_unresolved";

    // Job
    public static final String JOB_QUEUED = "job_queued";
    public static final String JOB_STARTED = "job_started";
    public static final String JOB_SUCCEEDED = "job_succeeded";
    public static final String JOB_FAILED = "job_failed";
    public static final String JOB_LOST = "job_lost";
    public static final String JOB_INTERRUPTED = "job_interrupted";
    public static final String JOB_CANCELLED = "job_cancelled";
    public static final String CONTAINER_CRASH = "container_crash";
    public static final String BOB_UNAVAILABLE = "bob_unavailable";
    public static final String RESULT_ACCEPTED = "result_accepted";
    public static final String RESULT_REJECTED = "result_rejected";

    // GitHub
    public static final String INTENT = "intent";
    public static final String INTENT_DONE = "intent_done";
    public static final String GITHUB_UNREACHABLE = "github_unreachable";
    public static final String RATE_LIMITED = "rate_limited";
    public static final String LABEL_REVERTED = "label_reverted";
    public static final String STAGE_BLOCKED = "stage_blocked";

    // Pull request
    public static final String BRANCH_PUSHED = "branch_pushed";
    public static final String PR_OPENED = "pr_opened";
    public static final String REVIEW_POSTED = "review_posted";
    public static final String CI_RUN_OBSERVED = "ci_run_observed";
    public static final String GATE_EVALUATED = "gate_evaluated";
    public static final String CI_RETRIGGER = "ci_retrigger";
    public static final String CI_ASSESSED = "ci_assessed";
    public static final String CI_WAIVER_GRANTED = "ci_waiver_granted";
    public static final String CI_WAIVER_REFUSED = "ci_waiver_refused";
    public static final String CI_ASSESS_UNAVAILABLE = "ci_assess_unavailable";
    public static final String BRANCH_UPDATED = "branch_updated";
    public static final String PR_MERGED = "pr_merged";
    public static final String PR_CLOSED = "pr_closed";
    public static final String JANITOR = "janitor";

    // Release
    public static final String RELEASE_MISSED = "release_missed";
    public static final String RELEASE_BUMP_OPENED = "release_bump_opened";
    public static final String RELEASE_BRANCH_CUT = "release_branch_cut";
    public static final String RELEASE_VERIFYING = "release_verifying";
    public static final String RELEASE_TAGGED = "release_tagged";
    public static final String VERIFICATION_FAILED = "verification_failed";
    public static final String TAG_CONFLICT = "tag_conflict";
    public static final String RELEASE_VERIFIED = "release_verified";

    // Alerts
    public static final String ALERT_RAISED = "alert_raised";
}
