package jchaos.watch;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jchaos.config.JchaosConfig;
import jchaos.config.PrivateFiles;
import jchaos.git.SafeDelete;

/**
 * The daemon-private copy of the CI assessment evidence, {@code $JCHAOS_HOME/ci-evidence/<pr>-<head_sha>-<run_id>/}
 * (architecture 9, 8.3.1). The directory is {@code 0700} and its files {@code 0600}; it is never bind-mounted. A
 * {@code ci-assess} agent can write to its own job directory, so waiver condition W3 reads the log from here only
 * ({@link #privateFailureLog}), and the launch copies the three files into the job directory
 * ({@link #launchFiles}).
 *
 * <p>Files are written through a temporary file and a rename, {@code ci-failure.log} first. Nothing here follows a
 * symbolic link, and a directory is deleted by its recorded path ({@link SafeDelete}).
 */
@ApplicationScoped
public class CiEvidenceStore {

    public static final String FAILURE_LOG = "ci-failure.log";
    public static final String RUN_JSON = "ci-run.json";
    public static final String HISTORY_JSON = "ci-history.json";

    /** In the order they are written. */
    private static final List<String> FILES = List.of(FAILURE_LOG, RUN_JSON, HISTORY_JSON);

    private static final Pattern DIRECTORY = Pattern.compile("(\\d+)-([0-9a-f]{40})-(\\d+)");
    private static final Pattern HEAD = Pattern.compile("[0-9a-f]{40}");
    /** More than any evidence file can be: 5 sections of 200 KiB, and the preface. */
    private static final int MAX_FILE_BYTES = 2 << 20;

    /** A directory of the evidence area, named by the PR, the head and the run it is for. */
    public record Entry(Path path, int prNumber, String headSha, long runId) {}

    private final JchaosConfig config;

    @Inject
    public CiEvidenceStore(JchaosConfig config) {
        this.config = config;
    }

    /** {@code $JCHAOS_HOME/ci-evidence}. */
    public Path root() {
        return config.home().resolve("ci-evidence");
    }

    /** The directory of one assessment: {@code ci-evidence/<pr_number>-<head_sha>-<run_id>}. */
    public Path directory(int prNumber, String headSha, long runId) {
        if (prNumber < 1 || runId < 1 || !HEAD.matcher(headSha).matches()) {
            throw new IllegalArgumentException("not a PR number, head SHA and run id");
        }
        return root().resolve(prNumber + "-" + headSha + "-" + runId);
    }

    // ---- writing

    /**
     * Writes the evidence, {@code ci-failure.log} first, each file atomically with mode {@code 0600} into a directory
     * of mode {@code 0700}. A file that exists is replaced.
     */
    public void write(int prNumber, String headSha, long runId, CiEvidence evidence) throws IOException {
        Path directory = directory(prNumber, headSha, runId);
        PrivateFiles.createDirectories(directory);
        atomicWrite(directory.resolve(FAILURE_LOG), evidence.failureLog());
        atomicWrite(directory.resolve(RUN_JSON), evidence.runJson());
        atomicWrite(directory.resolve(HISTORY_JSON), evidence.historyJson());
    }

    private static void atomicWrite(Path target, String content) throws IOException {
        Path temporary =
                Files.createTempFile(target.getParent(), "." + target.getFileName() + ".", ".tmp", PrivateFiles.fileAttribute());
        try {
            Files.write(temporary, content.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    // ---- reading

    /** Whether all three files of the assessment are there. */
    public boolean isComplete(int prNumber, String headSha, long runId) {
        Path directory = directory(prNumber, headSha, runId);
        return FILES.stream().allMatch(name -> Files.isRegularFile(directory.resolve(name), LinkOption.NOFOLLOW_LINKS));
    }

    /**
     * The daemon's own {@code ci-failure.log} for the run, the only source of waiver condition W3. Empty if the file
     * is missing, is not a regular file (a link is not followed), is too large or is not UTF-8.
     */
    public Optional<String> privateFailureLog(int prNumber, String headSha, long runId) {
        return read(directory(prNumber, headSha, runId).resolve(FAILURE_LOG));
    }

    /**
     * The files the launch of a {@code ci-assess} job copies into its job directory, by file name: put them into
     * {@code LaunchRequest.files()}, which writes them atomically ({@code 0600}) before the container starts. Empty
     * unless all three files are there, in which case the job is not ready to launch.
     */
    public Optional<Map<String, String>> launchFiles(int prNumber, String headSha, long runId) {
        Path directory = directory(prNumber, headSha, runId);
        Map<String, String> files = new LinkedHashMap<>();
        for (String name : FILES) {
            Optional<String> content = read(directory.resolve(name));
            if (content.isEmpty()) {
                return Optional.empty();
            }
            files.put(name, content.get());
        }
        return Optional.of(files);
    }

    private static Optional<String> read(Path file) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || attributes.size() > MAX_FILE_BYTES) {
                return Optional.empty();
            }
            return Optional.of(StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(Files.readAllBytes(file)))
                    .toString());
        } catch (IOException e) {
            // Missing, unreadable or not UTF-8: no usable copy.
            return Optional.empty();
        }
    }

    // ---- listing and deleting

    /** The directories of the evidence area whose names have the form {@code <pr>-<head_sha>-<run_id>}. */
    public List<Entry> entries() {
        List<Entry> entries = new ArrayList<>();
        if (!Files.isDirectory(root(), LinkOption.NOFOLLOW_LINKS)) {
            return entries;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(root())) {
            for (Path path : stream) {
                Matcher name = DIRECTORY.matcher(path.getFileName().toString());
                if (name.matches()) {
                    entries.add(new Entry(path, Integer.parseInt(name.group(1)), name.group(2), Long.parseLong(name.group(3))));
                }
            }
        } catch (IOException | NumberFormatException e) {
            throw new IllegalStateException("cannot list the CI evidence area", e);
        }
        return entries;
    }

    /** When the directory was last changed (not following a link), the age the retention backstop counts from. */
    public Instant modified(Entry entry) throws IOException {
        return Files.readAttributes(entry.path(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                .lastModifiedTime()
                .toInstant();
    }

    /** Deletes the directory by its recorded path, removing a symbolic link as a link and never following it. */
    public void delete(Entry entry) throws IOException {
        SafeDelete.deleteTree(config.home(), entry.path());
    }

    /**
     * Deletes every directory of a PR (the PR was merged or closed).
     *
     * @return how many directories were deleted
     */
    public int deleteForPr(int prNumber) throws IOException {
        int deleted = 0;
        for (Entry entry : entries()) {
            if (entry.prNumber() == prNumber) {
                delete(entry);
                deleted++;
            }
        }
        return deleted;
    }
}
