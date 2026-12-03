package jchaos.github;

import java.util.regex.Pattern;
import jchaos.config.JchaosConfig;

/**
 * Enforces the strict git ref allowlist of architecture 11:
 * <ul>
 *   <li>Pushes allow only {@code backport/*}, {@code release-prep/*}, create-only {@code release/*}, and release tags;
 *   <li>Branch deletion allows only {@code backport/*} and {@code release-prep/*};
 *   <li>The base branch and {@code jchaos} are never pushed directly;
 *   <li>Force-pushes and moving or deleting tags are forbidden;
 *   <li>Every ref is validated against git ref format rules.
 * </ul>
 */
public final class RefAllowlist {

    public static final String BACKPORT_PREFIX = "backport/";
    public static final String RELEASE_PREP_PREFIX = "release-prep/";
    public static final String RELEASE_PREFIX = "release/";
    public static final String SYSTEM_BRANCH = "jchaos";

    private static final Pattern SLUG_PATTERN = Pattern.compile("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$");
    private static final Pattern RELEASE_TAG_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$");

    private final String baseBranch;
    private final String releaseBranchPrefix;

    public RefAllowlist(JchaosConfig config) {
        this(config.repo().baseBranch(), config.repo().releaseBranchPrefix());
    }

    public RefAllowlist(String baseBranch, String releaseBranchPrefix) {
        this.baseBranch = requireValidBaseBranch(baseBranch);
        this.releaseBranchPrefix = releaseBranchPrefix != null && !releaseBranchPrefix.isBlank()
                ? releaseBranchPrefix
                : RELEASE_PREFIX;
    }

    public static String requireValidSlug(String slug) {
        if (slug == null || !SLUG_PATTERN.matcher(slug).matches() || slug.contains("..")) {
            throw new IllegalArgumentException("invalid repository slug: " + slug);
        }
        return slug;
    }

    public static String requireValidBaseBranch(String baseBranch) {
        if (baseBranch == null || baseBranch.isBlank() || SYSTEM_BRANCH.equals(baseBranch)
                || !isValidRefName(baseBranch)) {
            throw new IllegalArgumentException("invalid base branch: " + baseBranch);
        }
        return baseBranch;
    }

    /**
     * Checks whether {@code branch} may be pushed.
     *
     * @param branch the branch name (e.g. {@code backport/JDK-8212345-fix})
     * @param allowFastForward whether advancing an existing branch is permitted (false for create-only)
     * @throws RefNotAllowedException if the branch is not allowed
     */
    public void requirePushBranchAllowed(String branch, boolean allowFastForward) {
        if (branch == null || !isValidRefName(branch)) {
            throw new RefNotAllowedException(String.valueOf(branch));
        }
        if (branch.equals(baseBranch) || branch.equals(SYSTEM_BRANCH)) {
            throw new RefNotAllowedException(branch);
        }
        if (branch.startsWith(BACKPORT_PREFIX) || branch.startsWith(RELEASE_PREP_PREFIX)) {
            return;
        }
        if (branch.startsWith(releaseBranchPrefix) || branch.startsWith(RELEASE_PREFIX)) {
            if (allowFastForward) {
                // release/* branches are strictly create-only (architecture 11)
                throw new RefNotAllowedException(branch + " (release branches are create-only)");
            }
            return;
        }
        throw new RefNotAllowedException(branch);
    }

    /**
     * Checks whether {@code tag} may be pushed (tags are create-only).
     *
     * @param tag the tag name (e.g. {@code jdk-11.0.34-ga})
     * @throws RefNotAllowedException if the tag is not allowed
     */
    public void requirePushTagAllowed(String tag) {
        if (tag == null || !isValidRefName(tag) || !RELEASE_TAG_PATTERN.matcher(tag).matches()) {
            throw new RefNotAllowedException(String.valueOf(tag));
        }
    }

    /**
     * Checks whether {@code branch} may be deleted.
     *
     * @param branch the branch name
     * @throws RefNotAllowedException if deletion of this branch is not permitted
     */
    public void requireDeleteBranchAllowed(String branch) {
        if (branch == null || !isValidRefName(branch)) {
            throw new RefNotAllowedException(String.valueOf(branch));
        }
        if (branch.startsWith(BACKPORT_PREFIX) || branch.startsWith(RELEASE_PREP_PREFIX)) {
            return;
        }
        throw new RefNotAllowedException(branch);
    }

    /**
     * Validates git ref format rules (consistent with {@code git check-ref-format}).
     */
    public static boolean isValidRefName(String ref) {
        if (ref == null || ref.isEmpty() || ref.length() > 255) {
            return false;
        }
        if (ref.startsWith("/") || ref.endsWith("/") || ref.contains("//") || ref.contains("..")) {
            return false;
        }
        if (ref.startsWith("-") || ref.endsWith(".lock") || ref.endsWith(".")) {
            return false;
        }
        if (ref.contains("@{") || ref.equals("@")) {
            return false;
        }
        for (int i = 0; i < ref.length(); i++) {
            char c = ref.charAt(i);
            if (c <= 0x20 || c == 0x7F) {
                return false;
            }
            if (c == '~' || c == '^' || c == ':' || c == '?' || c == '*' || c == '[' || c == '\\') {
                return false;
            }
        }
        String[] parts = ref.split("/");
        for (String part : parts) {
            if (part.isEmpty() || part.startsWith(".") || part.endsWith(".lock")) {
                return false;
            }
        }
        return true;
    }
}
