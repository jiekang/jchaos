package jchaos.ops;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import jchaos.config.PrivateFiles;
import jchaos.model.Ulid;

/**
 * The files under {@code $JCHAOS_HOME} that {@code jchaosctl} and the daemon share (architecture 14.4, 10.2): the
 * {@code commands/} directory, its {@code rejected/} subdirectory and the {@code PAUSE} file. This is the writer side,
 * used by {@code jchaosctl}; {@link CommandConsumer} is the reader.
 */
public final class CommandFiles {

    public static final String COMMANDS_DIR = "commands";
    public static final String REJECTED_DIR = "rejected";
    public static final String PAUSE_FILE = "PAUSE";

    private static final ObjectMapper JSON = new ObjectMapper();

    private CommandFiles() {}

    public static Path commandsDirectory(Path home) {
        return home.resolve(COMMANDS_DIR);
    }

    public static Path rejectedDirectory(Path home) {
        return commandsDirectory(home).resolve(REJECTED_DIR);
    }

    public static Path pauseFile(Path home) {
        return home.resolve(PAUSE_FILE);
    }

    /**
     * Writes a command file: {@code commands/<epoch-millis>-<ulid>.json.tmp}, renamed to {@code .json} with an atomic
     * move, so the daemon never reads a half-written file. The file is created {@code 0600}.
     *
     * @return the command id
     */
    public static String write(Path home, Clock clock, OperatorCommand.Name command, Map<String, String> args)
            throws IOException {
        String id = new Ulid(clock).next();
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("schema", OperatorCommand.SCHEMA);
        document.put("id", id);
        document.put("ts", clock.instant().toString());
        document.put("command", command.wire());
        document.put("args", new LinkedHashMap<>(args));
        byte[] bytes;
        try {
            bytes = JSON.writeValueAsBytes(document);
        } catch (JsonProcessingException e) {
            throw new IOException("the command is not serialisable", e);
        }

        Path directory = commandsDirectory(home);
        PrivateFiles.createDirectories(directory);
        String name = clock.millis() + "-" + id + ".json";
        Path temporary = directory.resolve(name + ".tmp");
        try (SeekableByteChannel channel = Files.newByteChannel(
                temporary, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), PrivateFiles.fileAttribute())) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
        }
        Files.move(temporary, directory.resolve(name), StandardCopyOption.ATOMIC_MOVE);
        return id;
    }

    /** Creates the {@code PAUSE} file, which stops dispatching even while the daemon is down. */
    public static void createPauseFile(Path home) throws IOException {
        PrivateFiles.createFile(pauseFile(home));
    }

    /** Removes the {@code PAUSE} file. @return whether it existed */
    public static boolean removePauseFile(Path home) throws IOException {
        return Files.deleteIfExists(pauseFile(home));
    }
}
