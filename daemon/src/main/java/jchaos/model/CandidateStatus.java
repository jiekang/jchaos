package jchaos.model;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * {@code candidates.status} (architecture 4.2.1, DDL of 14.1). The lower-case {@link #wire()} form is the column value.
 */
public enum CandidateStatus {
    DISCOVERED,
    STAGED,
    EXCLUDED,
    BLOCKED,
    QUEUED,
    AUTHORING,
    PR_OPEN,
    REVIEWING,
    FIXING,
    MERGING,
    MERGED,
    CLOSED,
    FAILED;

    private static final Set<CandidateStatus> TERMINAL =
            EnumSet.of(MERGED, EXCLUDED, CLOSED, FAILED);

    /** The value stored in {@code candidates.status}, for example {@code pr_open}. */
    public String wire() {
        return name().toLowerCase(Locale.ROOT);
    }

    /**
     * Terminal states: the candidate's issue is closed when it reaches one (architecture 4.2.1, 8.4). Nothing
     * reopens them.
     */
    public boolean isTerminal() {
        return TERMINAL.contains(this);
    }

    /**
     * The {@code status:*} label that mirrors this status (architecture 4.3). {@link #MERGING} has no label of its own
     * and shows as {@code status:reviewing}.
     */
    public String label() {
        CandidateStatus shown = this == MERGING ? REVIEWING : this;
        return "status:" + shown.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    public static CandidateStatus fromWire(String value) {
        for (CandidateStatus status : values()) {
            if (status.wire().equals(value)) {
                return status;
            }
        }
        throw new IllegalArgumentException("unknown candidate status: " + value);
    }

    /** The {@code status:*} label of a status, or empty if {@code label} is not one of the mirror labels. */
    public static Optional<CandidateStatus> fromLabel(String label) {
        for (CandidateStatus status : values()) {
            if (status != MERGING && status.label().equals(label)) {
                return Optional.of(status);
            }
        }
        return Optional.empty();
    }
}
