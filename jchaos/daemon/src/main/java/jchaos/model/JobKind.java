package jchaos.model;

import java.util.Locale;

/**
 * The six job kinds of architecture section 5.1. The {@link #wire()} form is what the {@code jobs.kind} column,
 * {@code job.json}, {@code result.json}, container labels and the {@code jchaos.*.<kind>} config keys use: the lower-case
 * name, except {@link #CI_ASSESS}, whose wire value is {@code ci-assess} with a hyphen.
 */
public enum JobKind {
    TRIAGE,
    AUTHOR,
    REVIEW,
    FIX,
    CI_ASSESS,
    RELEASE;

    /** The name used in SQLite, JSON documents, container labels and file names: lower case, {@code ci-assess} hyphenated. */
    public String wire() {
        return name().toLowerCase(Locale.ROOT).replace('_', '-');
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
