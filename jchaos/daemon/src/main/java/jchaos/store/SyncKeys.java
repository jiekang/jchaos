package jchaos.store;

/**
 * The {@code sync_state} keys (architecture 14.2). {@code EventCatalogueTest} checks this class against the table in the
 * document. The values of {@code release:<tag>} and {@code release_bump:<tag>} are JSON, see
 * {@link jchaos.release.ReleaseRecord} and {@link jchaos.release.ReleaseBumpRecord}.
 */
public final class SyncKeys {

    private SyncKeys() {}

    /** Kernel boot ID at the last startup (architecture 3.4.2). */
    public static final String BOOT_ID = "boot_id";

    /** The operating mode at the last startup; a different {@code jchaos.mode} writes {@code mode_changed}. */
    public static final String MODE = "mode";

    /** Timestamp of the last successful watch cycle, the heartbeat. */
    public static final String LAST_WATCH_OK = "last_watch_ok";

    /** Timestamp written at the start of every watch cycle to indicate watcher liveness. */
    public static final String LAST_HEARTBEAT_AT = "last_heartbeat_at";

    public static final String LAST_SCAN_OK = "last_scan_ok";
    public static final String LAST_SCAN_STARTED = "last_scan_started";

    /** Timestamp of the last daily scan completion or catch-up scan. */
    public static final String LAST_SCAN_AT = "last_scan_at";

    /** Start of the current daily scan failure; absent when the daily scan has succeeded. */
    public static final String SCAN_FAILED_SINCE = "scan_failed_since";

    /** The fixed first-scan start date. */
    public static final String SCAN_SINCE = "scan_since";

    /** SHA of {@code refs/remotes/upstream-jdk/master} at the last scan, the high-water mark. */
    public static final String UPSTREAM_TIP = "upstream_tip";

    /** SHA of {@code refs/remotes/upstream-jdk/master} at the last daily scan. */
    public static final String UPSTREAM_JDK_TIP = "upstream_jdk_tip";

    public static final String ISSUES_WATERMARK = "issues_watermark";
    public static final String ISSUES_ETAG = "issues_etag";
    public static final String PRS_ETAG = "prs_etag";

    /** Issue number of {@code [jchaos] Control}. */
    public static final String CONTROL_ISSUE = "control_issue";

    /** Issue number of the current daily summary. */
    public static final String DAILY_ISSUE = "daily_issue";

    /** Issue number of the {@code [jchaos] ALERT} issue. */
    public static final String ALERT_ISSUE = "alert_issue";

    /** Key prefix of the per-candidate published signatures (architecture 4.4.1). */
    public static final String PUBLISHED_PREFIX = "published:";

    /** Id of the last {@code scan_completed} event whose daily summary was posted. */
    public static final String SUMMARISED_SCAN = "summarised_scan";

    /** UTC date of the last daily report posted. */
    public static final String LAST_REPORT_DATE = "last_report_date";

    /** Id of the last event the progress comments on issues and PRs have covered. */
    public static final String PROGRESS_CURSOR = "progress_cursor";

    /** Start of the current GitHub outage; absent when GitHub is reachable. */
    public static final String GITHUB_UNREACHABLE_SINCE = "github_unreachable_since";

    /** {@code true} after the operator command {@code pause}, {@code false} after {@code resume}. */
    public static final String DISPATCH_PAUSED = "dispatch_paused";

    /** {@code true} while the watcher last saw the {@code jchaos-paused} label on the control issue. */
    public static final String CONTROL_LABEL_PAUSED = "control_label_paused";

    /** End of a Bob-outage pause, or empty. */
    public static final String DISPATCH_PAUSED_UNTIL = "dispatch_paused_until";

    /** {@code true} while the dispatcher last saw the {@code PAUSE} file. */
    public static final String PAUSE_FILE_SEEN = "pause_file_seen";

    /** Consecutive Bob authentication or outage failures (alert at 3). */
    public static final String BOB_UNAVAILABLE_STREAK = "bob_unavailable_streak";

    /** Key prefix of the release records. */
    public static final String RELEASE_PREFIX = "release:";

    /** Key prefix of the version-bump records. */
    public static final String RELEASE_BUMP_PREFIX = "release_bump:";

    /** The key of the release record of {@code tag}. */
    public static String release(String tag) {
        return RELEASE_PREFIX + tag;
    }

    /** The key of the published signature of the issue of {@code bugId}. */
    public static String published(String bugId) {
        return PUBLISHED_PREFIX + bugId;
    }

    /** The key of the version-bump record of {@code tag}. */
    public static String releaseBump(String tag) {
        return RELEASE_BUMP_PREFIX + tag;
    }
}
