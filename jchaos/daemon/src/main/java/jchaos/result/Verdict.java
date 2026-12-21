package jchaos.result;

/** The verdict of one {@code failures[]} entry of a {@code ci-assess} result (architecture 7.3, 14.3). */
public enum Verdict {
    UNRELATED,
    RELATED,
    UNKNOWN;

    /** The lower-case value of {@code result.json}. */
    public String wire() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }

    public static Verdict fromWire(String value) {
        for (Verdict verdict : values()) {
            if (verdict.wire().equals(value)) {
                return verdict;
            }
        }
        throw new IllegalArgumentException("unknown verdict: " + value);
    }
}
