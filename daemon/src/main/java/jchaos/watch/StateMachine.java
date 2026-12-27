package jchaos.watch;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import jchaos.config.Mode;
import jchaos.model.CandidateStatus;

/**
 * Validates candidate status transitions according to the state machine in architecture 8.1.
 */
public final class StateMachine {

    private static final Map<CandidateStatus, Set<CandidateStatus>> ALLOWED_TRANSITIONS = new EnumMap<>(CandidateStatus.class);

    static {
        // DISCOVERED transitions
        ALLOWED_TRANSITIONS.put(CandidateStatus.DISCOVERED, EnumSet.of(
                CandidateStatus.EXCLUDED,
                CandidateStatus.QUEUED,
                CandidateStatus.STAGED,
                CandidateStatus.BLOCKED,
                CandidateStatus.FAILED
        ));

        // STAGED transitions
        ALLOWED_TRANSITIONS.put(CandidateStatus.STAGED, EnumSet.of(
                CandidateStatus.QUEUED,
                CandidateStatus.BLOCKED,
                CandidateStatus.FAILED
        ));

        // BLOCKED transitions
        ALLOWED_TRANSITIONS.put(CandidateStatus.BLOCKED, EnumSet.of(
                CandidateStatus.QUEUED,
                CandidateStatus.FAILED
        ));

        // QUEUED transitions
        ALLOWED_TRANSITIONS.put(CandidateStatus.QUEUED, EnumSet.of(
                CandidateStatus.AUTHORING,
                CandidateStatus.FAILED
        ));

        // AUTHORING transitions
        ALLOWED_TRANSITIONS.put(CandidateStatus.AUTHORING, EnumSet.of(
                CandidateStatus.PR_OPEN,
                CandidateStatus.BLOCKED,
                CandidateStatus.FAILED
        ));

        // PR_OPEN transitions
        ALLOWED_TRANSITIONS.put(CandidateStatus.PR_OPEN, EnumSet.of(
                CandidateStatus.REVIEWING,
                CandidateStatus.FIXING,
                CandidateStatus.CLOSED,
                CandidateStatus.FAILED
        ));

        // REVIEWING transitions
        ALLOWED_TRANSITIONS.put(CandidateStatus.REVIEWING, EnumSet.of(
                CandidateStatus.FIXING,
                CandidateStatus.MERGING,
                CandidateStatus.CLOSED,
                CandidateStatus.FAILED
        ));

        // FIXING transitions
        ALLOWED_TRANSITIONS.put(CandidateStatus.FIXING, EnumSet.of(
                CandidateStatus.PR_OPEN,
                CandidateStatus.REVIEWING,
                CandidateStatus.BLOCKED,
                CandidateStatus.CLOSED,
                CandidateStatus.FAILED
        ));

        // MERGING transitions
        ALLOWED_TRANSITIONS.put(CandidateStatus.MERGING, EnumSet.of(
                CandidateStatus.MERGED,
                CandidateStatus.REVIEWING,
                CandidateStatus.FIXING,
                CandidateStatus.FAILED
        ));

        // Terminal states have no valid transitions out
        ALLOWED_TRANSITIONS.put(CandidateStatus.MERGED, Collections.emptySet());
        ALLOWED_TRANSITIONS.put(CandidateStatus.EXCLUDED, Collections.emptySet());
        ALLOWED_TRANSITIONS.put(CandidateStatus.FAILED, Collections.emptySet());
        ALLOWED_TRANSITIONS.put(CandidateStatus.CLOSED, Collections.emptySet());
    }

    private StateMachine() {}

    /**
     * Checks if transitioning from {@code from} to {@code to} is valid.
     */
    public static boolean isValidTransition(CandidateStatus from, CandidateStatus to) {
        if (from == null || to == null) {
            return false;
        }
        if (from == to) {
            return true;
        }
        Set<CandidateStatus> allowed = ALLOWED_TRANSITIONS.get(from);
        return allowed != null && allowed.contains(to);
    }

    /**
     * Validates that transitioning from {@code from} to {@code to} is allowed.
     *
     * @throws IllegalStateException if the transition is not allowed
     */
    public static void validateTransition(CandidateStatus from, CandidateStatus to) {
        if (!isValidTransition(from, to)) {
            throw new IllegalStateException("Invalid candidate status transition from " + from + " to " + to);
        }
    }

    /**
     * Resolves the target status on triage acceptance based on mode and prerequisite state.
     */
    public static CandidateStatus onTriageAccepted(Mode mode, boolean hasUnmergedPrerequisites) {
        if (mode == Mode.STAGE) {
            return CandidateStatus.STAGED;
        }
        return hasUnmergedPrerequisites ? CandidateStatus.BLOCKED : CandidateStatus.QUEUED;
    }

    /**
     * Resolves the target status when promoting a staged candidate to production.
     */
    public static CandidateStatus onPromotionFromStaged(boolean hasUnmergedPrerequisites) {
        return hasUnmergedPrerequisites ? CandidateStatus.BLOCKED : CandidateStatus.QUEUED;
    }
}
