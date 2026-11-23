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

    /** Timestamp of the last successful watch cycle, the heartbeat. */
    public static final String LAST_WATCH_OK = "last_watch_ok";

    public static final String LAST_SCAN_OK = "last_scan_ok";
    public static final String LAST_SCAN_STARTED = "last_scan_started";

    /** The fixed first-scan start date. */
    public static final String SCAN_SINCE = "scan_since";

    /** SHA of {@code refs/remotes/upstream-jdk/master} at the last scan, the high-water mark. */
    public static final String UPSTREAM_TIP = "upstream_tip";

    public static final String ISSUES_WATERMARK = "issues_watermark";
    public static final String ISSUES_ETAG = "issues_etag";
    public static final String PRS_ETAG = "prs_etag";

    /** Issue number of {@code [jchaos] Control}. */
    public static final String CONTROL_ISSUE = "control_issue";

    /** Issue number of the current daily summary. */
    public static final String DAILY_ISSUE = "daily_issue";

    /** End of a Bob-outage pause, or empty. */
    public static final String DISPATCH_PAUSED_UNTIL = "dispatch_paused_until";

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

    /** The key of the version-bump record of {@code tag}. */
    public static String releaseBump(String tag) {
        return RELEASE_BUMP_PREFIX + tag;
    }
}
