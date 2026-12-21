package jchaos.github;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import jchaos.model.CandidateStatus;

/** The label vocabulary of architecture 4.3. The Gateway creates every label of {@link #ALL} at startup. */
public final class Labels {

    private Labels() {}

    /** Marks a candidate issue. */
    public static final String BACKPORT = "backport";

    public static final String REVIEW_APPROVED = "review:approved";
    public static final String CI_SAFE_TO_MERGE = "ci:safe-to-merge";
    public static final String CPU_SECURITY = "cpu-security";

    /** Human kill switch, only valid on the control issue. */
    public static final String JCHAOS_PAUSED = "jchaos-paused";

    /** The {@code status:*} mirror labels, one per candidate status except {@code merging}. */
    public static final Set<String> STATUS_LABELS;

    /** Every label the system needs to exist. */
    public static final Set<String> ALL;

    static {
        Set<String> status = new LinkedHashSet<>();
        Arrays.stream(CandidateStatus.values())
                .filter(s -> s != CandidateStatus.MERGING)
                .forEach(s -> status.add(s.label()));
        STATUS_LABELS = Collections.unmodifiableSet(status);

        Set<String> all = new LinkedHashSet<>();
        all.add(BACKPORT);
        all.addAll(status);
        all.add(REVIEW_APPROVED);
        all.add(CI_SAFE_TO_MERGE);
        all.add(CPU_SECURITY);
        all.add(JCHAOS_PAUSED);
        ALL = Collections.unmodifiableSet(all);
    }

    /** Whether the system, not a human, owns the label (a human edit is reverted). */
    public static boolean isSystemOwned(String label) {
        return BACKPORT.equals(label)
                || STATUS_LABELS.contains(label)
                || REVIEW_APPROVED.equals(label)
                || CI_SAFE_TO_MERGE.equals(label)
                || CPU_SECURITY.equals(label);
    }

    /**
     * The argument check of {@code setIssueLabels} and {@code setPullLabels}.
     *
     * @throws IllegalArgumentException if a label is not system-owned
     */
    public static void requireSystemOwned(Set<String> labels) {
        for (String label : labels) {
            if (!isSystemOwned(label)) {
                throw new IllegalArgumentException("not a system-owned label: " + label);
            }
        }
    }
}
