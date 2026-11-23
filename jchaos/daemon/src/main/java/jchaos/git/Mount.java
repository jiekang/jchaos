package jchaos.git;

import java.nio.file.Path;

/**
 * One bind mount of a job container.
 *
 * @param hostPath      the path on the host
 * @param containerPath the absolute path in the container
 * @param readOnly      whether the mount is read-only
 */
public record Mount(Path hostPath, String containerPath, boolean readOnly) {}
