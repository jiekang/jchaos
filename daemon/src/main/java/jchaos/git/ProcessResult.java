package jchaos.git;

import java.time.Duration;

/**
 * The outcome of a command that started.
 *
 * @param exitCode        the exit status, or -1 if the child was killed after {@code timedOut}
 * @param stdout          captured standard output, truncated to {@link ProcessSpec#maxOutputBytes()}
 * @param stderr          captured standard error, truncated likewise
 * @param timedOut        whether the timeout expired and the child was killed
 * @param outputTruncated whether either stream was cut at the limit
 * @param duration        the wall-clock time the command took
 */
public record ProcessResult(
        int exitCode, String stdout, String stderr, boolean timedOut, boolean outputTruncated, Duration duration) {

    public boolean success() {
        return !timedOut && exitCode == 0;
    }
}
