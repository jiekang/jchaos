package jchaos.result;

/**
 * The {@code outcome} values of {@code result.json} (architecture 7.3). {@link #UNRELATED}, {@link #RELATED} and
 * {@link #INCONCLUSIVE} are the outcomes of a {@code ci-assess} job. There is no outcome that asks a human for help.
 */
public enum Outcome {
    ACCEPT,
    EXCLUDE,
    READY,
    CANNOT_BACKPORT,
    CI_UNRELATED,
    APPROVE,
    REQUEST_CHANGES,
    REJECT,
    UNRELATED,
    RELATED,
    INCONCLUSIVE
}
