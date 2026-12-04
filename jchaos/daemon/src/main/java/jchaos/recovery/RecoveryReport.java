package jchaos.recovery;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What the recovery pass did, step by step (architecture 3.4.3). The {@code steps} map is the {@code steps} detail of
 * the {@code recovery_pass} event: step name to {@link #OK}, {@link #REPAIRED}, {@link #SKIPPED} or {@link #FAILED}.
 *
 * @param steps the outcome of every step, in the order the steps ran
 */
public record RecoveryReport(Map<String, String> steps) {

    /** The step found nothing to do. */
    public static final String OK = "ok";

    /** The step found something wrong and fixed it. */
    public static final String REPAIRED = "repaired";

    /** The step does not apply in this mode. */
    public static final String SKIPPED = "skipped";

    /** The step threw: the pass went on, and the next start runs it again. */
    public static final String FAILED = "failed";

    public static final String REPAIR_GIT = "repair_git";
    public static final String CHECK_SQLITE = "check_sqlite";
    public static final String HARVEST_RESULTS = "harvest_results";
    public static final String REATTACH_OR_REQUEUE = "reattach_or_requeue";
    public static final String RESET_WORKSPACES = "reset_workspaces";
    public static final String RECONCILE_GITHUB = "reconcile_github";
    public static final String RELEASE_DISPATCHER = "release_dispatcher";

    public RecoveryReport {
        steps = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(steps));
    }

    /** Whether no step failed. */
    public boolean complete() {
        return !steps.containsValue(FAILED);
    }
}
