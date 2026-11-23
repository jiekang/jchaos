package jchaos.model;

/**
 * The five job kinds of architecture section 5.1. The lower-case {@link #wire()} form is what the {@code jobs.kind}
 * column, {@code job.json}, {@code result.json}, container labels and the {@code jchaos.*.<kind>} config keys use.
 */
public enum JobKind {
    TRIAGE,
    AUTHOR,
    REVIEW,
    FIX,
    RELEASE;

    /** The lower-case name used in SQLite, JSON documents, container labels and file names. */
    public String wire() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }

    /** Whether the job runs the Bob agent. Only {@link #RELEASE} runs a deterministic script instead. */
    public boolean usesAgent() {
        return this != RELEASE;
    }

    public static JobKind fromWire(String value) {
        for (JobKind kind : values()) {
            if (kind.wire().equals(value)) {
                return kind;
            }
        }
        throw new IllegalArgumentException("unknown job kind: " + value);
    }
}
