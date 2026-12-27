package jchaos.watch.prereq;

import java.util.Collections;
import java.util.List;
import java.util.Optional;
import jchaos.store.CandidatePrerequisite;

/**
 * Result of evaluating and resolving reported prerequisites for a candidate (architecture 5.3.1).
 */
public record PrerequisiteResolution(
        Status status,
        Optional<String> failureReason,
        List<CandidatePrerequisite> prerequisites) {

    public enum Status {
        /** All prerequisites are resolved and already merged on master (or no prerequisites needed). */
        ALL_MERGED,
        /** Prerequisites are valid and recorded, but one or more are not yet merged. */
        BLOCKED,
        /** A prerequisite commit could not be found or verified on upstream. */
        UNRESOLVED,
        /** Adding the prerequisite edge would create a cycle. */
        CYCLE,
        /** Adding the prerequisite edge would exceed maximum allowed depth. */
        DEPTH
    }

    public PrerequisiteResolution {
        prerequisites = List.copyOf(prerequisites);
    }

    public static PrerequisiteResolution allMerged(List<CandidatePrerequisite> prerequisites) {
        return new PrerequisiteResolution(Status.ALL_MERGED, Optional.empty(), prerequisites);
    }

    public static PrerequisiteResolution blocked(List<CandidatePrerequisite> prerequisites) {
        return new PrerequisiteResolution(Status.BLOCKED, Optional.empty(), prerequisites);
    }

    public static PrerequisiteResolution unresolved(String prereqBugId) {
        return new PrerequisiteResolution(
                Status.UNRESOLVED,
                Optional.of("PREREQUISITE_UNRESOLVED (" + prereqBugId + ")"),
                Collections.emptyList());
    }

    public static PrerequisiteResolution cycle() {
        return new PrerequisiteResolution(
                Status.CYCLE,
                Optional.of("PREREQUISITE_CYCLE"),
                Collections.emptyList());
    }

    public static PrerequisiteResolution depth() {
        return new PrerequisiteResolution(
                Status.DEPTH,
                Optional.of("PREREQUISITE_DEPTH"),
                Collections.emptyList());
    }
}
