package jchaos.recovery.reconcile;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What {@link GitHubReconciler#reconcile()} did.
 *
 * @param done     how often each row of the table of 3.4.4 was applied
 * @param failures how many candidates or releases could not be reconciled (the next start tries again)
 */
public record ReconcileReport(Map<ReconcileRow, Integer> done, int failures) {

    public ReconcileReport {
        done = Map.copyOf(done);
    }

    /** How often {@code row} was applied. */
    public int count(ReconcileRow row) {
        return done.getOrDefault(row, 0);
    }

    /** The number of applied rows. */
    public int total() {
        return done.values().stream().mapToInt(Integer::intValue).sum();
    }

    /** The non-zero counts by row name, for the {@code recovery_pass} event. */
    public Map<String, Integer> counts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        new EnumMap<>(done).forEach((row, n) -> counts.put(row.wire(), n));
        return counts;
    }
}
