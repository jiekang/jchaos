package jchaos.watch;

/**
 * The three files of the CI assessment evidence (architecture 8.3.1, 14.3), as text.
 *
 * @param failureLog  {@code ci-failure.log}: the end of the log of each failed job, untrusted ({@link CiFailureLog})
 * @param runJson     {@code ci-run.json}: run id, head SHA, base SHA and every job of the run, as GitHub reports them
 * @param historyJson {@code ci-history.json}: the conclusion of each failed job in recent runs on other refs
 */
public record CiEvidence(String failureLog, String runJson, String historyJson) {}
