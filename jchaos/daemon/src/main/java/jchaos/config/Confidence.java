package jchaos.config;

/**
 * The confidence levels of a {@code ci-assess} result and the values of {@code ci.waiver.min-confidence}
 * (architecture 8.3.1, 10.1). Ordered from the weakest to the strongest, so {@link #atLeast} is the "at least" of
 * waiver condition W2.
 */
public enum Confidence {
    LOW,
    MEDIUM,
    HIGH;

    /** Whether this level is the same as or stronger than {@code minimum}. */
    public boolean atLeast(Confidence minimum) {
        return compareTo(minimum) >= 0;
    }
}
