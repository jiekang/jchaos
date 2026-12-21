package jchaos.result;

/**
 * The {@code category} of one {@code failures[]} entry of a {@code ci-assess} result (architecture 14.3). It is
 * informative and not tied to the verdict: the daemon takes no decision from it.
 */
public enum FailureCategory {
    FLAKY_TEST,
    INFRASTRUCTURE,
    PREEXISTING,
    UNRELATED_AREA,
    CAUSED_BY_CHANGE;

    /** The hyphenated lower-case value of {@code result.json}, for example {@code flaky-test}. */
    public String wire() {
        return name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
    }

    public static FailureCategory fromWire(String value) {
        for (FailureCategory category : values()) {
            if (category.wire().equals(value)) {
                return category;
            }
        }
        throw new IllegalArgumentException("unknown category: " + value);
    }
}
