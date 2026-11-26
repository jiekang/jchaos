package jchaos.ops;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/** The kernel boot id, which tells a host reboot from a daemon-only restart (architecture 3.4.2). */
public final class BootId {

    public static final Path PROC = Path.of("/proc/sys/kernel/random/boot_id");

    private BootId() {}

    /** The boot id in {@code file}, or empty where there is none (not Linux). */
    public static Optional<String> read(Path file) {
        try {
            String text = Files.readString(file).strip();
            return text.isEmpty() ? Optional.empty() : Optional.of(text);
        } catch (IOException e) {
            return Optional.empty();
        }
    }
}
