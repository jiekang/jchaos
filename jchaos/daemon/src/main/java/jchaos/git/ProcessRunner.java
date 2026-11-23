package jchaos.git;

/**
 * The only way to run {@code git} and {@code podman} (implementation guide 13.1.1). No shell, an explicit timeout on
 * every call, secrets only through the environment, bounded output capture.
 */
public interface ProcessRunner {

    /**
     * Runs the command to completion or to the timeout. A non-zero exit status or a timeout is reported in the result,
     * not thrown.
     *
     * @throws ProcessException if the executable cannot be started
     */
    ProcessResult run(ProcessSpec spec);

    /**
     * Runs the command and requires success.
     *
     * @throws ProcessException if the command cannot be started, times out, or exits non-zero
     */
    default ProcessResult runChecked(ProcessSpec spec) {
        ProcessResult result = run(spec);
        if (result.timedOut()) {
            throw new ProcessException("timed out after " + spec.timeout() + ": " + spec.describe(), result);
        }
        if (result.exitCode() != 0) {
            throw new ProcessException("exit " + result.exitCode() + ": " + spec.describe(), result);
        }
        return result;
    }
}
