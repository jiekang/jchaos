package jchaos.github;

/** The outcome of {@code POST /actions/runs/{run_id}/rerun-failed-jobs}. */
public enum RerunResult {
    /** GitHub accepted the request: the failed jobs of the run, and the jobs that need them, run again. */
    ACCEPTED,
    /** GitHub refused: the run is still in progress, is too old to re-run, or no longer exists. */
    NOT_RERUNNABLE
}
