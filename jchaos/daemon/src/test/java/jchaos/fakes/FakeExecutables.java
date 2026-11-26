package jchaos.fakes;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import jchaos.git.ProcessSpec;

/**
 * The fake-executable harness (implementation guide 13.4): a temporary directory of small bash scripts that stand in
 * for {@code git}, {@code podman} and any other tool, and that later work packages reuse. Every call is recorded, so a
 * test can assert on the exact argument vectors, the working directories and the environment the code under test
 * produced, without a network, Podman or a real repository.
 *
 * <pre>{@code
 * FakeExecutables fakes = FakeExecutables.in(tempDir);
 * fakes.respond("git", 0, "abc123\n", "");
 * ProcessSpec spec = fakes.pin(ProcessSpec.of(Duration.ofSeconds(5), "git", "rev-parse", "HEAD"));
 * }</pre>
 */
public final class FakeExecutables {

    private static final String FIELD = "\u001f";
    private static final String CWD = "\u001e";

    private final Path bin;

    private FakeExecutables(Path bin) {
        this.bin = bin;
    }

    /** Creates the harness with its scripts in {@code dir/bin}. */
    public static FakeExecutables in(Path dir) {
        try {
            return new FakeExecutables(Files.createDirectories(dir.resolve("bin")));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The directory that holds the scripts. */
    public Path bin() {
        return bin;
    }

    /**
     * Installs {@code name} as a script. The call is recorded first, then {@code body} (bash) runs. The script can use
     * {@code "$@"} and the environment of the call. The system directories are appended to the script's own
     * {@code PATH} so that it can use {@code cat}, {@code sleep} and the like; the code under test still finds only the
     * fakes.
     */
    public FakeExecutables script(String name, String body) {
        Path script = bin.resolve(name);
        String text = "#!/bin/bash\n"
                + "{ printf '%s" + CWD + "' \"$PWD\"; if [ $# -gt 0 ]; then printf '%s" + FIELD
                + "' \"$@\"; fi; printf '\\n'; } >> '" + log(name) + "'\n"
                + "PATH=\"$PATH:/usr/bin:/bin\"\n"
                + body + "\n";
        try {
            Files.writeString(script, text);
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return this;
    }

    /** Installs {@code name} so that it prints {@code stdout} and {@code stderr} and exits with {@code exitCode}. */
    public FakeExecutables respond(String name, int exitCode, String stdout, String stderr) {
        return script(
                name,
                "printf '%s' " + quote(stdout) + "\nprintf '%s' " + quote(stderr) + " >&2\nexit " + exitCode);
    }

    /** {@code spec} with {@code PATH} set to the scripts only, so the real tools are never reached. */
    public ProcessSpec pin(ProcessSpec spec) {
        return spec.withEnv("PATH", bin.toString());
    }

    /** The calls of {@code name} so far, oldest first. */
    public List<Call> calls(String name) {
        Path log = log(name);
        if (!Files.exists(log)) {
            return List.of();
        }
        try {
            List<Call> calls = new ArrayList<>();
            for (String line : Files.readAllLines(log)) {
                int split = line.indexOf(CWD);
                String rest = line.substring(split + 1);
                List<String> args = rest.isEmpty() ? List.of() : List.of(rest.split(FIELD, -1));
                calls.add(new Call(Path.of(line.substring(0, split)), args.isEmpty() ? args : args.subList(0, args.size() - 1)));
            }
            return calls;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Path log(String name) {
        return bin.resolve(name + ".calls");
    }

    /** One recorded invocation: where it ran and its arguments (without the executable name). */
    public record Call(Path workingDir, List<String> args) {}

    private static String quote(String text) {
        return "'" + text.replace("'", "'\\''") + "'";
    }
}
