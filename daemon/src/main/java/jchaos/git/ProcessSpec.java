package jchaos.git;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * One external command. There is never a shell: {@code command} is an argument vector. The timeout is mandatory
 * (security rules: no infinite waits).
 *
 * @param command        the executable followed by its arguments
 * @param workingDir     the working directory, or the daemon's if empty
 * @param env            variables added to the (otherwise minimal) environment of the child
 * @param secretEnvNames the names in {@code env} whose values are secrets: never logged and never part of an exception
 *                       message. A secret reaches a child only through the environment, never as an argument
 * @param stdin          text written to the child's standard input, then closed
 * @param timeout        the wall-clock limit; the child is killed when it is exceeded
 * @param maxOutputBytes the limit applied separately to captured stdout and stderr; longer output is truncated
 */
public record ProcessSpec(
        List<String> command,
        Optional<Path> workingDir,
        Map<String, String> env,
        Set<String> secretEnvNames,
        Optional<String> stdin,
        Duration timeout,
        int maxOutputBytes) {

    /** The default capture limit: 1 MiB per stream. */
    public static final int DEFAULT_MAX_OUTPUT_BYTES = 1 << 20;

    public ProcessSpec {
        command = List.copyOf(command);
        if (command.isEmpty()) {
            throw new IllegalArgumentException("command must not be empty");
        }
        env = Map.copyOf(env);
        secretEnvNames = Set.copyOf(secretEnvNames);
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        if (maxOutputBytes <= 0) {
            throw new IllegalArgumentException("maxOutputBytes must be positive");
        }
        if (!env.keySet().containsAll(secretEnvNames)) {
            throw new IllegalArgumentException("secretEnvNames must name variables in env");
        }
    }

    /** A command with the given timeout, no extra environment, no stdin, and the default output limit. */
    public static ProcessSpec of(Duration timeout, String... command) {
        return new ProcessSpec(
                List.of(command), Optional.empty(), Map.of(), Set.of(), Optional.empty(), timeout, DEFAULT_MAX_OUTPUT_BYTES);
    }

    public ProcessSpec in(Path dir) {
        return new ProcessSpec(command, Optional.of(dir), env, secretEnvNames, stdin, timeout, maxOutputBytes);
    }

    public ProcessSpec withEnv(String name, String value) {
        Map<String, String> copy = new java.util.LinkedHashMap<>(env);
        copy.put(name, value);
        return new ProcessSpec(command, workingDir, copy, secretEnvNames, stdin, timeout, maxOutputBytes);
    }

    /** Adds a variable whose value is a secret. */
    public ProcessSpec withSecretEnv(String name, String value) {
        Map<String, String> copy = new java.util.LinkedHashMap<>(env);
        copy.put(name, value);
        Set<String> secrets = new java.util.LinkedHashSet<>(secretEnvNames);
        secrets.add(name);
        return new ProcessSpec(command, workingDir, copy, secrets, stdin, timeout, maxOutputBytes);
    }

    public ProcessSpec withStdin(String text) {
        return new ProcessSpec(command, workingDir, env, secretEnvNames, Optional.of(text), timeout, maxOutputBytes);
    }

    /** The command line for logs and messages: arguments only, never environment values. */
    public String describe() {
        return String.join(" ", command);
    }

    /**
     * Names only: the default record text would print {@code env} (a secret among it) and {@code stdin} (which can
     * carry one), and a spec ends up in a log line or an assertion message easily.
     */
    @Override
    public String toString() {
        return "ProcessSpec[command=" + describe()
                + ", workingDir=" + workingDir.map(Path::toString).orElse("-")
                + ", env=" + new java.util.TreeSet<>(env.keySet())
                + ", secretEnvNames=" + new java.util.TreeSet<>(secretEnvNames)
                + ", stdin=" + (stdin.isPresent() ? "yes" : "no")
                + ", timeout=" + timeout
                + ", maxOutputBytes=" + maxOutputBytes + "]";
    }
}
