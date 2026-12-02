package jchaos.git;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link ProcessRunner} on {@link ProcessBuilder} (architecture 3.1.1): no shell, an explicit timeout that kills the
 * whole process tree, a minimal environment plus the variables of the spec, bounded output capture, and secrets that
 * never leave the environment of the child (not in messages, and their values are masked in captured output).
 *
 * <p>The executable is looked up in the {@code PATH} that the child gets, not in the daemon's, so that a spec (or a
 * test harness) can pin the tools it runs. Relative and empty {@code PATH} entries are ignored.
 */
public final class DefaultProcessRunner implements ProcessRunner {

    /** Variables copied from the daemon's environment: enough for git and rootless Podman, nothing else. */
    static final java.util.List<String> INHERITED_ENV =
            java.util.List.of("PATH", "HOME", "USER", "XDG_RUNTIME_DIR", "TMPDIR");

    private static final String MASK = "***";
    private static final int MIN_SECRET_LENGTH = 4;
    private static final Duration KILL_WAIT = Duration.ofSeconds(5);
    private static final Duration READER_WAIT = Duration.ofSeconds(5);

    private final Clock clock;

    public DefaultProcessRunner(Clock clock) {
        this.clock = clock;
    }

    @Override
    public ProcessResult run(ProcessSpec spec) {
        Map<String, String> env = environment(spec);
        ProcessBuilder builder = new ProcessBuilder(resolved(spec, env.get("PATH")));
        spec.workingDir().ifPresent(dir -> builder.directory(dir.toFile()));
        builder.environment().clear();
        builder.environment().putAll(env);

        Instant start = clock.instant();
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            throw new ProcessException("cannot start: " + spec.describe(), e);
        }

        // Secrets are masked before the output is cut to its limit, so a secret that straddles the limit cannot leave a
        // readable prefix: the capture reads up to the longest secret beyond the limit and finish() trims afterwards.
        List<String> secrets = secretValues(spec);
        int overlap = secrets.stream().mapToInt(s -> s.getBytes(StandardCharsets.UTF_8).length).max().orElse(0);
        int captureLimit = (int) Math.min(Integer.MAX_VALUE, (long) spec.maxOutputBytes() + overlap);
        Capture out = new Capture(process.getInputStream(), captureLimit);
        Capture err = new Capture(process.getErrorStream(), captureLimit);
        Thread outThread = Thread.ofVirtual().name("process-stdout").start(out);
        Thread errThread = Thread.ofVirtual().name("process-stderr").start(err);
        Thread inThread = Thread.ofVirtual().name("process-stdin").start(() -> feed(process.getOutputStream(), spec));

        boolean timedOut = false;
        try {
            if (!process.waitFor(spec.timeout().toNanos(), TimeUnit.NANOSECONDS)) {
                timedOut = true;
                killTree(process);
            }
            join(outThread);
            join(errThread);
            join(inThread);
        } catch (InterruptedException e) {
            killTree(process);
            Thread.currentThread().interrupt();
            throw new ProcessException("interrupted: " + spec.describe(), e);
        } finally {
            out.close();
            err.close();
        }

        Duration duration = Duration.between(start, clock.instant());
        int exit = timedOut ? -1 : process.exitValue();
        Finished stdout = finish(out, secrets, spec.maxOutputBytes());
        Finished stderr = finish(err, secrets, spec.maxOutputBytes());
        return new ProcessResult(
                exit, stdout.text(), stderr.text(), timedOut, stdout.truncated() || stderr.truncated(), duration);
    }

    private record Finished(String text, boolean truncated) {}

    /** Masks the captured text, drops a secret that the capture cut in half, and applies the output limit. */
    private static Finished finish(Capture capture, List<String> secrets, int limit) {
        String text = mask(capture.text(), secrets);
        boolean truncated = capture.truncated();
        if (truncated) {
            text = withoutPartialSecret(text, secrets);
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > limit) {
            text = new String(bytes, 0, limit, StandardCharsets.UTF_8);
            truncated = true;
        }
        return new Finished(text, truncated);
    }

    private static Map<String, String> environment(ProcessSpec spec) {
        Map<String, String> env = new LinkedHashMap<>();
        for (String name : INHERITED_ENV) {
            String value = System.getenv(name);
            if (value != null) {
                env.put(name, value);
            }
        }
        env.put("LC_ALL", "C");
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.putAll(spec.env());
        return env;
    }

    /** Looks a bare command name up in the child's {@code PATH}; Java would use the daemon's. */
    private static java.util.List<String> resolved(ProcessSpec spec, String path) {
        java.util.List<String> command = new java.util.ArrayList<>(spec.command());
        String name = command.get(0);
        if (name.contains("/")) {
            return command;
        }
        if (path != null) {
            for (String dir : path.split(":", -1)) {
                // An empty or relative entry means the working directory, which can be an agent-writable one.
                if (!dir.startsWith("/")) {
                    continue;
                }
                Path candidate = Path.of(dir, name);
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    command.set(0, candidate.toString());
                    return command;
                }
            }
        }
        throw new ProcessException("cannot start: " + spec.describe(), new IOException("executable not found: " + name));
    }

    private static void feed(OutputStream stdin, ProcessSpec spec) {
        try (OutputStream stream = stdin) {
            Optional<String> text = spec.stdin();
            if (text.isPresent()) {
                stream.write(text.get().getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            // The child exited or closed its stdin before reading everything: not an error of the runner.
        }
    }

    /**
     * Kills the child and every descendant, then waits briefly for the exit. The descendants are listed first and the
     * parent is killed before them, so that it cannot start another process while its children are being killed.
     */
    private static void killTree(Process process) {
        List<ProcessHandle> descendants = process.descendants().toList();
        process.destroyForcibly();
        descendants.forEach(ProcessHandle::destroyForcibly);
        try {
            process.waitFor(KILL_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void join(Thread thread) throws InterruptedException {
        thread.join(READER_WAIT);
    }

    /** The secret values of the spec worth masking, longest first so that a secret inside another one is not left. */
    private static List<String> secretValues(ProcessSpec spec) {
        List<String> values = new ArrayList<>();
        for (String name : spec.secretEnvNames()) {
            String secret = spec.env().get(name);
            if (secret != null && secret.length() >= MIN_SECRET_LENGTH) {
                values.add(secret);
            }
        }
        values.sort((a, b) -> Integer.compare(b.length(), a.length()));
        return values;
    }

    private static String mask(String text, List<String> secrets) {
        String masked = text;
        for (String secret : secrets) {
            masked = masked.replace(secret, MASK);
        }
        return masked;
    }

    /** Removes a trailing piece of a secret (a secret that the capture limit cut in half). */
    private static String withoutPartialSecret(String text, List<String> secrets) {
        int cut = 0;
        for (String secret : secrets) {
            int longest = Math.min(secret.length() - 1, text.length());
            for (int k = longest; k > cut; k--) {
                if (text.endsWith(secret.substring(0, k))) {
                    cut = k;
                    break;
                }
            }
        }
        return text.substring(0, text.length() - cut);
    }

    /** Reads a stream to its end, keeping at most {@code limit} bytes and discarding the rest. */
    private static final class Capture implements Runnable {
        private final InputStream stream;
        private final int limit;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final AtomicBoolean truncated = new AtomicBoolean();

        Capture(InputStream stream, int limit) {
            this.stream = stream;
            this.limit = limit;
        }

        @Override
        public void run() {
            byte[] chunk = new byte[8192];
            try {
                int read;
                while ((read = stream.read(chunk)) >= 0) {
                    synchronized (buffer) {
                        int room = limit - buffer.size();
                        if (read > room) {
                            truncated.set(true);
                        }
                        if (room > 0) {
                            buffer.write(chunk, 0, Math.min(read, room));
                        }
                    }
                }
            } catch (IOException e) {
                // The stream was closed under us after a kill: what was read so far is the capture.
            }
        }

        String text() {
            synchronized (buffer) {
                return buffer.toString(StandardCharsets.UTF_8);
            }
        }

        boolean truncated() {
            return truncated.get();
        }

        void close() {
            try {
                stream.close();
            } catch (IOException e) {
                // Nothing more to release.
            }
        }
    }
}
