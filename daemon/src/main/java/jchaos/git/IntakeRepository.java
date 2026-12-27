package jchaos.git;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import jchaos.config.PrivateFiles;

/**
 * The daemon-owned bare repository {@code intake/<job_id>.git} that receives an agent's commits (architecture 9.1 rule
 * 2). The commits arrive as a {@code git bundle}, which the daemon treats as untrusted bytes: it checks the size of the
 * file before reading it, writes the configuration of the repository itself (no hooks, {@code fsckObjects}, alternates
 * to the mirror so that the bundle's prerequisite objects resolve), fetches {@code HEAD} of the bundle into
 * {@code refs/agent/head}, and runs every check of architecture 8.2 step 1 on it with plumbing and without a checkout.
 * Only a bundle that passes is fetched into the mirror, under the mirror lock.
 *
 * <p>Git never runs in the worktree here: {@code git} gets this repository as {@code --git-dir} through
 * {@link GitCommand} and nothing from the job directory but the bundle's bytes.
 */
public final class IntakeRepository {

    /** The size limit of a bundle: a backport is a few commits. */
    public static final long MAX_BUNDLE_BYTES = 64L << 20;

    /** The ref of the intake repository that holds the agent's tip. */
    public static final String AGENT_REF = "refs/agent/head";

    private static final Pattern SHA = Pattern.compile("[0-9a-f]{40}");
    private static final int DETAIL_LIMIT = 200;

    /** Why a bundle was refused. Each one is an {@code INVALID_RESULT} of the job (architecture 7.5.1). */
    public enum Reason {
        BUNDLE_MISSING,
        BUNDLE_TOO_LARGE,
        BUNDLE_CORRUPT,
        HEAD_MISMATCH,
        NOT_DESCENDANT,
        NO_COMMITS,
        FORBIDDEN_PATH,
        CREDENTIAL_CONTENT,
        BAD_IDENTITY
    }

    /** The outcome of {@link #harvest}. */
    public sealed interface Harvest {

        /** The bundle passed every check. {@code changedPaths} is the content of the change. */
        record Accepted(String headSha, List<String> changedPaths) implements Harvest {}

        /** {@code detail} is short, free of control characters, and never repeats a secret. */
        record Rejected(Reason reason, String detail) implements Harvest {}
    }

    private final ProcessRunner runner;
    private final Path home;
    private final MirrorLock mirrorLock;

    public IntakeRepository(ProcessRunner runner, Path home, MirrorLock mirrorLock) {
        this.runner = runner;
        this.home = home.toAbsolutePath().normalize();
        this.mirrorLock = mirrorLock;
    }

    /** The directory of the job's intake repository. */
    public Path path(String jobId) {
        return GitCommand.intakePath(home, jobId);
    }

    /** The ref in the mirror that {@link #fetchIntoMirror} creates for a job. */
    public static String mirrorRef(String jobId) {
        return "refs/jchaos/intake/" + jobId;
    }

    /** Creates an empty intake repository, replacing a leftover of an earlier attempt. */
    public Path create(String jobId) {
        Path repository = path(jobId);
        try {
            SafeDelete.deleteTree(home, repository);
            PrivateFiles.createDirectories(repository.getParent());
            runner.runChecked(GitCommand.withoutRepository(home)
                    .spec("init", "--bare", "--quiet", "--template=", repository.toString()));
            // Our own configuration, not whatever git init wrote: no hooks, objects are checked on the way in.
            Files.writeString(
                    repository.resolve("config"),
                    """
                    [core]
                    \trepositoryformatversion = 0
                    \tfilemode = true
                    \tbare = true
                    \thooksPath = /dev/null
                    \tfsmonitor = false
                    [transfer]
                    \tfsckObjects = true
                    [fetch]
                    \tfsckObjects = true
                    [receive]
                    \tfsckObjects = true
                    [gc]
                    \tauto = 0
                    """);
            Path alternates = repository.resolve("objects").resolve("info").resolve("alternates");
            Files.createDirectories(alternates.getParent());
            Files.writeString(alternates, GitCommand.mirrorPath(home).resolve("objects") + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException("cannot create the intake repository", e);
        }
        return repository;
    }

    /**
     * Fetches the bundle and runs the checks of architecture 8.2 step 1.
     *
     * @param bundle       the untrusted file {@code jobs/<job_id>/result.bundle}
     * @param baseSha      the {@code base_sha} of the job (40 hex digits)
     * @param headSha      the {@code head_sha} of the result (40 hex digits)
     * @param expected     the identity every commit must carry, the one the daemon recorded for the job (never read
     *                     from the agent's files)
     * @param secretValues the daemon's secrets, which must not appear in the added lines
     */
    public Harvest harvest(
            String jobId,
            Path bundle,
            String baseSha,
            String headSha,
            GitIdentity expected,
            Collection<String> secretValues) {
        requireSha(baseSha);
        requireSha(headSha);

        Optional<Harvest.Rejected> unusable = checkFile(bundle);
        if (unusable.isPresent()) {
            return unusable.get();
        }

        GitCommand git = GitCommand.forIntake(home, jobId);
        ProcessResult fetched = runner.run(git.allowing(GitCommand.Protocol.FILE)
                .spec("fetch", "--quiet", "--no-tags", "--no-write-fetch-head", "--", bundle.toString(), "+HEAD:" + AGENT_REF));
        if (!fetched.success()) {
            return rejected(Reason.BUNDLE_CORRUPT, "git could not read the bundle");
        }

        GitReader reader = new GitReader(runner, git);
        Optional<String> tip = reader.resolve(AGENT_REF);
        if (tip.isEmpty() || !tip.get().equals(headSha)) {
            return rejected(Reason.HEAD_MISMATCH, "the bundle tip is not head_sha");
        }
        if (!reader.exists(baseSha) || !reader.isAncestor(baseSha, headSha)) {
            return rejected(Reason.NOT_DESCENDANT, "the bundle tip does not descend from base_sha");
        }
        if (baseSha.equals(headSha)) {
            return rejected(Reason.NO_COMMITS, "the bundle holds no commit");
        }

        List<GitReader.ChangedEntry> entries = reader.changedEntries(baseSha, headSha);
        for (GitReader.ChangedEntry entry : entries) {
            Optional<String> forbidden = forbiddenChange(entry);
            if (forbidden.isPresent()) {
                return rejected(Reason.FORBIDDEN_PATH, forbidden.get());
            }
        }
        Optional<String> credential = CredentialScan.find(reader.addedLines(baseSha, headSha), secretValues);
        if (credential.isPresent()) {
            return rejected(Reason.CREDENTIAL_CONTENT, credential.get());
        }
        for (GitReader.CommitIdentity identity : reader.identities(baseSha, headSha)) {
            if (!identity.isBy(expected)) {
                return rejected(Reason.BAD_IDENTITY, "commit " + identity.sha().substring(0, 12)
                        + " is not by the expected identity " + expected.name() + " <" + expected.email() + ">");
            }
        }
        return new Harvest.Accepted(headSha, entries.stream().map(GitReader.ChangedEntry::path).toList());
    }

    /**
     * Fetches the verified tip into the mirror as {@link #mirrorRef}, under the mirror lock, and returns the ref. The
     * mirror keeps the objects (it prunes only in the disk guard, after 30 days), so the Gateway can push from it.
     * The ref is deleted with the job directory ({@link #deleteMirrorRef}).
     */
    public String fetchIntoMirror(String jobId, String headSha) {
        requireSha(headSha);
        String target = mirrorRef(jobId);
        mirrorLock.run(() -> {
            GitCommand mirror = GitCommand.forMirror(home)
                    .allowing(GitCommand.Protocol.FILE)
                    .withConfig("fetch.fsckObjects=true");
            runner.runChecked(mirror.spec(
                    "fetch", "--quiet", "--no-tags", "--no-write-fetch-head", "--", path(jobId).toString(),
                    "+" + AGENT_REF + ":" + target));
            Optional<String> landed = new GitReader(runner, GitCommand.forMirror(home)).resolve(target);
            if (landed.isEmpty() || !landed.get().equals(headSha)) {
                throw new IllegalStateException("the mirror ref does not hold the verified commit");
            }
        });
        return target;
    }

    /**
     * The job ids that have a {@code refs/jchaos/intake/<job_id>} ref in the mirror, for the orphan sweep of the
     * recovery pass (architecture 3.4.3 step 5). A ref whose last component is not a job id is ignored: this daemon
     * never creates one.
     */
    public List<String> listIntakeRefs() {
        if (!Files.isDirectory(GitCommand.mirrorPath(home))) {
            return List.of();
        }
        String prefix = "refs/jchaos/intake/";
        ProcessResult listing = runner.runChecked(
                GitCommand.forMirror(home).spec("for-each-ref", "--format=%(refname)", prefix));
        return listing.stdout().lines()
                .map(String::strip)
                .filter(ref -> ref.startsWith(prefix))
                .map(ref -> ref.substring(prefix.length()))
                .filter(jchaos.model.Ulid::isValid)
                .sorted()
                .toList();
    }

    /**
     * Restores the mirror ref of a job from the retained bundle after the mirror was cloned again (architecture 3.4.3
     * step 1, 3.4.4 first row): the same checks as {@link #harvest}, then {@link #fetchIntoMirror}.
     *
     * @return the harvest outcome; the ref exists in the mirror only for {@link Harvest.Accepted}
     */
    public Harvest restoreIntoMirror(
            String jobId,
            Path bundle,
            String baseSha,
            String headSha,
            GitIdentity expected,
            Collection<String> secretValues) {
        create(jobId);
        Harvest harvest = harvest(jobId, bundle, baseSha, headSha, expected, secretValues);
        if (harvest instanceof Harvest.Accepted accepted) {
            fetchIntoMirror(jobId, accepted.headSha());
        }
        return harvest;
    }

    /**
     * Deletes {@link #mirrorRef} from the mirror, under the mirror lock. Idempotent: a missing ref (or a missing
     * mirror) is fine. The objects stay in the mirror until the disk guard's {@code git gc} (architecture 9).
     */
    public void deleteMirrorRef(String jobId) {
        path(jobId); // rejects anything that is not a job id (ULID), so it cannot name another ref
        if (!Files.isDirectory(GitCommand.mirrorPath(home))) {
            return;
        }
        String ref = mirrorRef(jobId);
        mirrorLock.run(() -> runner.runChecked(GitCommand.forMirror(home).spec("update-ref", "-d", ref)));
    }

    /** Deletes the intake repository of the job by its recorded path, without following links. */
    public void delete(String jobId) {
        try {
            SafeDelete.deleteTree(home, path(jobId));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot delete the intake repository", e);
        }
    }

    /** A path or mode the agent's commits must not carry (architecture 8.2 step 1). */
    static Optional<String> forbiddenChange(GitReader.ChangedEntry entry) {
        String path = entry.path();
        if (path.isEmpty() || path.startsWith("/") || path.indexOf('\\') >= 0) {
            return Optional.of("a path outside the repository");
        }
        for (String component : path.split("/", -1)) {
            String lower = component.toLowerCase(Locale.ROOT);
            if (lower.isEmpty() || lower.equals(".") || lower.equals("..")) {
                return Optional.of("a path outside the repository");
            }
            if (lower.equals(".git")) {
                return Optional.of("a path inside .git");
            }
            if (lower.equals(".github")) {
                return Optional.of("a change under .github");
            }
        }
        if (!entry.status().equals("D") && (entry.newMode().equals("120000") || entry.newMode().equals("160000"))) {
            return Optional.of(entry.newMode().equals("120000") ? "a symbolic link" : "a submodule");
        }
        return Optional.empty();
    }

    private static Optional<Harvest.Rejected> checkFile(Path bundle) {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(bundle, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            return Optional.of(rejected(Reason.BUNDLE_MISSING, "no bundle"));
        } catch (IOException e) {
            return Optional.of(rejected(Reason.BUNDLE_MISSING, "the bundle cannot be read"));
        }
        if (!attributes.isRegularFile()) {
            return Optional.of(rejected(Reason.BUNDLE_MISSING, "the bundle is not a regular file"));
        }
        if (attributes.size() > MAX_BUNDLE_BYTES) {
            return Optional.of(rejected(Reason.BUNDLE_TOO_LARGE, "the bundle exceeds " + MAX_BUNDLE_BYTES + " bytes"));
        }
        return Optional.empty();
    }

    private static Harvest.Rejected rejected(Reason reason, String detail) {
        String clean = detail.replaceAll("[\\p{Cntrl}]", "?");
        return new Harvest.Rejected(reason, clean.length() > DETAIL_LIMIT ? clean.substring(0, DETAIL_LIMIT) : clean);
    }

    private static void requireSha(String sha) {
        if (sha == null || !SHA.matcher(sha).matches()) {
            throw new IllegalArgumentException("not a full commit id");
        }
    }
}
