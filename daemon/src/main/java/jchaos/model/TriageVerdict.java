package jchaos.model;

import java.util.Locale;

/** {@code candidates.triage_verdict} and the triage {@code outcome} of {@code result.json} (architecture 7.3). */
public enum TriageVerdict {
    ACCEPT,
    EXCLUDE;

    public String wire() {
        return name();
    }

    public static TriageVerdict fromWire(String value) {
        return valueOf(value.toUpperCase(Locale.ROOT));
    }
}
