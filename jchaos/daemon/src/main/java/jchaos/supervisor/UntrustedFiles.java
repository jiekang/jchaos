package jchaos.supervisor;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import jchaos.config.PrivateFiles;

/**
 * The only way the daemon reads or replaces a file in a job directory, which the agent can write (architecture 9.1,
 * WP2.5). A file is opened without following a symbolic link, must be a regular file, and its size is checked in bytes
 * before a byte is read, so a link to {@code /etc/shadow}, a device or a file of many gigabytes costs nothing.
 */
final class UntrustedFiles {

    private UntrustedFiles() {}

    /**
     * The content of a regular file of at most {@code maxBytes}, decoded as strict UTF-8, or empty if the file does not
     * exist, is a link or not a regular file, is too large, or is not UTF-8.
     */
    static Optional<String> readText(Path file, int maxBytes) throws IOException {
        Optional<byte[]> bytes = readBytes(file, maxBytes, false);
        if (bytes.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes.get()))
                    .toString());
        } catch (CharacterCodingException e) {
            return Optional.empty();
        }
    }

    /**
     * The last {@code maxLines} non-blank lines within the last {@code maxBytes} of a regular file, oldest first. A
     * line cut by the window is dropped. Empty for a missing file, a link or something that is not a regular file.
     */
    static List<String> tailLines(Path file, int maxBytes, int maxLines) throws IOException {
        Optional<byte[]> bytes = readBytes(file, maxBytes, true);
        if (bytes.isEmpty()) {
            return List.of();
        }
        String text = new String(bytes.get(), StandardCharsets.UTF_8);
        List<String> lines = new ArrayList<>(List.of(text.split("\n", -1)));
        if (windowCutTheFile(file, bytes.get().length) && !lines.isEmpty()) {
            lines.removeFirst();
        }
        List<String> kept = lines.stream().map(String::strip).filter(line -> !line.isEmpty()).toList();
        return kept.subList(Math.max(0, kept.size() - maxLines), kept.size());
    }

    /** The last {@code maxBytes} of a regular file as text (invalid bytes replaced), or an empty string. */
    static String tailText(Path file, int maxBytes) throws IOException {
        return readBytes(file, maxBytes, true).map(bytes -> new String(bytes, StandardCharsets.UTF_8)).orElse("");
    }

    private static boolean windowCutTheFile(Path file, int read) throws IOException {
        return Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).size() > read;
    }

    private static Optional<byte[]> readBytes(Path file, int maxBytes, boolean tail) throws IOException {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            return Optional.empty();
        }
        if (!attributes.isRegularFile() || (!tail && attributes.size() > maxBytes)) {
            return Optional.empty();
        }
        // NOFOLLOW_LINKS again at open time: the file may have been swapped for a link since the check.
        try (SeekableByteChannel channel =
                Files.newByteChannel(file, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
            long size = channel.size();
            if (tail) {
                channel.position(Math.max(0, size - maxBytes));
            } else if (size > maxBytes) {
                return Optional.empty();
            }
            ByteBuffer buffer = ByteBuffer.allocate((int) Math.min(size, (long) maxBytes));
            while (buffer.hasRemaining() && channel.read(buffer) > 0) {
                // read until full or end of file
            }
            return Optional.of(java.util.Arrays.copyOf(buffer.array(), buffer.position()));
        } catch (IOException e) {
            // A link swapped in after the check makes the open fail (ELOOP): the file does not count.
            if (Files.isSymbolicLink(file)) {
                return Optional.empty();
            }
            throw e;
        }
    }

    /**
     * Replaces {@code target} with {@code content} (mode 0600) through a temporary file and a rename, so that a link or
     * a file that the agent put at {@code target} is replaced and never written through.
     */
    static void replace(Path target, byte[] content) throws IOException {
        Path temporary = Files.createTempFile(target.getParent(), "." + target.getFileName() + ".", ".tmp", PrivateFiles.fileAttribute());
        try {
            Files.write(temporary, content);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
