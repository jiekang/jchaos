package jchaos.git;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Read-only git queries on one daemon-owned repository (the mirror or an intake repository), through
 * {@link GitCommand} and {@link ProcessRunner}. None of them takes the mirror lock, and none of them checks anything
 * out: they read objects and refs with plumbing, with {@code --no-ext-diff} and {@code --no-textconv} wherever a diff
 * is produced (architecture 9.1 rules 1 to 3).
 *
 * <p>An output that was cut at the capture limit is an error, never a short answer: a check that reads a truncated
 * diff would pass what it did not see.
 */
public final class GitReader {

    private static final String FIELD = "\u001f";
    private static final Pattern BUG_ID = Pattern.compile("[0-9]{1,12}");
    private static final int DIFF_OUTPUT_BYTES = 64 << 20;

    private final ProcessRunner runner;
    private final GitCommand git;

    public GitReader(ProcessRunner runner, GitCommand git) {
        this.runner = runner;
        this.git = git;
    }

    /** The commit a ref or a (possibly abbreviated) sha names, or empty. */
    public Optional<String> resolve(String ref) {
        ProcessResult result = run(git.spec(
                "rev-parse", "--verify", "--quiet", "--end-of-options", GitCommand.requireArgument(ref) + "^{commit}"));
        if (result.exitCode() == 1) {
            return Optional.empty();
        }
        return Optional.of(checked(result, "rev-parse").stdout().strip());
    }

    /** Whether the object exists. */
    public boolean exists(String sha) {
        ProcessResult result = run(git.spec("cat-file", "-e", GitCommand.requireArgument(sha) + "^{object}"));
        if (result.success()) {
            return true;
        }
        if (result.exitCode() == 1 || result.exitCode() == 128) {
            return false;
        }
        checked(result, "cat-file");
        return false;
    }

    /** Whether {@code ancestor} is an ancestor of, or equal to, {@code descendant}. */
    public boolean isAncestor(String ancestor, String descendant) {
        ProcessResult result = run(git.spec(
                "merge-base",
                "--is-ancestor",
                GitCommand.requireArgument(ancestor),
                GitCommand.requireArgument(descendant)));
        if (result.exitCode() == 0) {
            return true;
        }
        if (result.exitCode() == 1) {
            return false;
        }
        checked(result, "merge-base");
        return false;
    }

    /** Whether {@code head} merges cleanly onto {@code base} with no conflicts. */
    public boolean canMergeCleanly(String base, String head) {
        ProcessResult result = run(git.spec(
                "merge-tree",
                "--write-tree",
                GitCommand.requireArgument(base),
                GitCommand.requireArgument(head)));
        return result.exitCode() == 0;
    }

    /** The first-parent commits of {@code until} that are not reachable from {@code since}, oldest first. */
    public List<UpstreamCommit> commitsBetween(Optional<String> since, String until) {
        String range = since.map(s -> GitCommand.requireArgument(s) + "..").orElse("") + GitCommand.requireArgument(until);
        return commits(List.of("log", "--first-parent", "--reverse", "--no-show-signature", "--format=" + COMMIT_FORMAT, range));
    }

    /** The first-parent commits of {@code until} committed at or after {@code since}, oldest first. */
    public List<UpstreamCommit> commitsSince(Instant since, String until) {
        List<UpstreamCommit> commits = commits(List.of(
                "log",
                "--first-parent",
                "--reverse",
                "--no-show-signature",
                "--max-age=" + since.getEpochSecond(),
                "--format=" + COMMIT_FORMAT,
                GitCommand.requireArgument(until)));
        return commits.stream().filter(c -> !c.committerDate().isBefore(since)).toList();
    }

    /** The oldest commit of {@code ref} whose subject starts with {@code <bugId>:}. */
    public Optional<UpstreamCommit> findByBug(String bugId, String ref) {
        return bugCommits(bugId, ref).stream().findFirst();
    }

    /** Whether a commit with subject {@code <bugId>:} is on {@code ref}. */
    public boolean hasBug(String bugId, String ref) {
        return !bugCommits(bugId, ref).isEmpty();
    }

    private List<UpstreamCommit> bugCommits(String bugId, String ref) {
        if (!BUG_ID.matcher(bugId).matches()) {
            throw new IllegalArgumentException("bug id must be digits only");
        }
        String prefix = bugId + ":";
        return commits(List.of(
                        "log",
                        "--reverse",
                        "--no-show-signature",
                        "--grep=^" + prefix,
                        "--format=" + COMMIT_FORMAT,
                        GitCommand.requireArgument(ref)))
                .stream()
                .filter(c -> c.subject().startsWith(prefix))
                .toList();
    }

    /** The content of {@code path} at {@code ref}, or empty if it does not exist. */
    public Optional<String> showFile(String ref, String path) {
        ProcessResult result = run(git.spec("cat-file", "blob", GitCommand.requireArgument(ref) + ":" + path));
        if (!result.success()) {
            return Optional.empty();
        }
        return Optional.of(checked(result, "cat-file").stdout());
    }

    /** The paths a commit changes (against its first parent, or against nothing for a root commit). */
    public List<String> changedPaths(String sha) {
        List<String> parents = parents(sha);
        if (!parents.isEmpty()) {
            return changedPaths(parents.get(0), sha);
        }
        ProcessResult result = checked(
                run(git.spec(
                        "diff-tree", "-r", "--root", "--name-only", "-z", "--no-renames", "--no-ext-diff",
                        "--no-textconv", "--no-commit-id", GitCommand.requireArgument(sha))),
                "diff-tree");
        return splitNul(result.stdout());
    }

    /** The paths changed between {@code base} and {@code head}. */
    public List<String> changedPaths(String base, String head) {
        ProcessResult result = checked(
                run(git.spec(
                        "diff", "--name-only", "-z", "--no-renames", "--no-ext-diff", "--no-textconv",
                        GitCommand.requireArgument(base), GitCommand.requireArgument(head))),
                "diff");
        return splitNul(result.stdout());
    }

    /** One changed file: {@code status} (A, M, D, T), the modes before and after, and the path. */
    public record ChangedEntry(String status, String oldMode, String newMode, String path) {}

    /** The changes between {@code base} and {@code head} with their file modes: symbolic links and submodules show. */
    public List<ChangedEntry> changedEntries(String base, String head) {
        ProcessResult result = checked(
                run(git.spec(
                        "diff", "--raw", "-z", "--no-abbrev", "--no-renames", "--no-ext-diff", "--no-textconv",
                        GitCommand.requireArgument(base), GitCommand.requireArgument(head))),
                "diff");
        List<String> tokens = splitNul(result.stdout());
        List<ChangedEntry> entries = new ArrayList<>();
        for (int i = 0; i + 1 < tokens.size(); i += 2) {
            // ":<old mode> <new mode> <old sha> <new sha> <status>" then the path
            String[] meta = tokens.get(i).substring(1).split(" ");
            entries.add(new ChangedEntry(meta[4], meta[0], meta[1], tokens.get(i + 1)));
        }
        return entries;
    }

    /** The lines added between {@code base} and {@code head}, without the leading {@code +}. */
    public List<String> addedLines(String base, String head) {
        ProcessResult result = checked(
                run(git.maxOutputBytes(DIFF_OUTPUT_BYTES)
                        .spec(
                                "diff", "-U0", "--no-color", "--no-renames", "--no-ext-diff", "--no-textconv",
                                GitCommand.requireArgument(base), GitCommand.requireArgument(head))),
                "diff");
        List<String> added = new ArrayList<>();
        boolean inHunk = false;
        for (String line : result.stdout().split("\n", -1)) {
            if (line.startsWith("diff --git ")) {
                inHunk = false;
            } else if (line.startsWith("@@")) {
                inHunk = true;
            } else if (inHunk && line.startsWith("+")) {
                added.add(line.substring(1));
            }
        }
        return added;
    }

    /** Author and committer of one commit. */
    public record CommitIdentity(String sha, String authorName, String authorEmail, String committerName, String committerEmail) {

        /** Whether author and committer are both exactly {@code expected}. */
        public boolean isBy(GitIdentity expected) {
            return expected.name().equals(authorName)
                    && expected.email().equals(authorEmail)
                    && expected.name().equals(committerName)
                    && expected.email().equals(committerEmail);
        }
    }

    /** The identities of the commits reachable from {@code head} but not from {@code base}. */
    public List<CommitIdentity> identities(String base, String head) {
        ProcessResult result = checked(
                run(git.spec(
                        "log", "--no-show-signature",
                        "--format=%H" + FIELD + "%an" + FIELD + "%ae" + FIELD + "%cn" + FIELD + "%ce",
                        GitCommand.requireArgument(base) + ".." + GitCommand.requireArgument(head))),
                "log");
        List<CommitIdentity> identities = new ArrayList<>();
        for (String line : result.stdout().split("\n")) {
            if (!line.isEmpty()) {
                String[] f = line.split(FIELD, -1);
                identities.add(new CommitIdentity(f[0], f[1], f[2], f[3], f[4]));
            }
        }
        return identities;
    }

    /** The parents of a commit, first parent first. */
    public List<String> parents(String sha) {
        ProcessResult result = checked(
                run(git.spec("rev-list", "--parents", "-n", "1", GitCommand.requireArgument(sha))), "rev-list");
        String[] ids = result.stdout().strip().split(" ");
        return List.of(ids).subList(1, ids.length);
    }

    /** Whether a commit has the same tree as its first parent. A root commit is not empty. */
    public boolean isEmptyCommit(String sha) {
        List<String> parents = parents(sha);
        if (parents.isEmpty()) {
            return false;
        }
        ProcessResult result = checked(
                run(git.spec("rev-parse", sha + "^{tree}", parents.get(0) + "^{tree}")), "rev-parse");
        List<String> trees = List.of(result.stdout().strip().split("\n"));
        return trees.get(0).equals(trees.get(1));
    }

    /** The subject of a commit, or empty if it does not exist. */
    public Optional<String> subject(String sha) {
        if (!exists(sha)) {
            return Optional.empty();
        }
        ProcessResult result = checked(
                run(git.spec("log", "-n", "1", "--no-show-signature", "--format=%s", GitCommand.requireArgument(sha))),
                "log");
        return Optional.of(result.stdout().strip());
    }

    // ---- plumbing

    private static final String COMMIT_FORMAT = "%H" + FIELD + "%ct" + FIELD + "%s";

    private List<UpstreamCommit> commits(List<String> args) {
        ProcessResult result = checked(run(git.spec(args)), args.get(0));
        List<UpstreamCommit> commits = new ArrayList<>();
        for (String line : result.stdout().split("\n")) {
            if (!line.isEmpty()) {
                String[] f = line.split(FIELD, 3);
                commits.add(new UpstreamCommit(f[0], f[2], Instant.ofEpochSecond(Long.parseLong(f[1]))));
            }
        }
        return commits;
    }

    private static List<String> splitNul(String text) {
        List<String> parts = new ArrayList<>();
        for (String part : text.split("\0")) {
            if (!part.isEmpty()) {
                parts.add(part);
            }
        }
        return parts;
    }

    /** Runs the command; a timeout is an error, any exit status is returned. */
    private ProcessResult run(ProcessSpec spec) {
        ProcessResult result = runner.run(spec);
        if (result.timedOut()) {
            throw new ProcessException("timed out after " + spec.timeout() + ": " + spec.describe(), result);
        }
        return result;
    }

    private static ProcessResult checked(ProcessResult result, String what) {
        if (result.exitCode() != 0) {
            throw new ProcessException("git " + what + " failed with exit " + result.exitCode(), result);
        }
        if (result.outputTruncated()) {
            throw new ProcessException("git " + what + " output exceeds the capture limit", result);
        }
        return result;
    }
}
