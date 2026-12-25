package jchaos.git;

import java.util.regex.Pattern;

/**
 * The name and email that every commit of an agent or of the daemon carries as author and committer. It is public
 * data, never a secret. In personal-access-token mode it is {@link #DEFAULT}; in GitHub App mode it is the bot
 * identity of the App ({@link #forBot(String, long)}).
 *
 * <p>The identity is a trust-boundary control: intake rejects commits by any other identity.
 *
 * @param name  the author and committer name
 * @param email the author and committer email
 */
public record GitIdentity(String name, String email) {

    /** {@code jchaos <jchaos@users.noreply.github.com>}, the identity of a personal access token installation. */
    public static final GitIdentity DEFAULT = new GitIdentity(GitCommand.IDENTITY_NAME, GitCommand.IDENTITY_EMAIL);

    private static final Pattern SLUG = Pattern.compile("[a-z0-9-]+");

    public GitIdentity {
        requireSafe("name", name);
        requireSafe("email", email);
    }

    /**
     * The identity GitHub attributes to a GitHub App: {@code <slug>[bot]} and
     * {@code <userId>+<slug>[bot]@users.noreply.github.com}.
     *
     * @param slug   the App's slug ({@code [a-z0-9-]+})
     * @param userId the numeric id of the {@code <slug>[bot]} user
     */
    public static GitIdentity forBot(String slug, long userId) {
        if (slug == null || !SLUG.matcher(slug).matches()) {
            throw new IllegalArgumentException("not a GitHub App slug");
        }
        if (userId <= 0) {
            throw new IllegalArgumentException("not a GitHub user id");
        }
        String login = slug + "[bot]";
        return new GitIdentity(login, userId + "+" + login + "@users.noreply.github.com");
    }

    private static void requireSafe(String field, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("the git identity " + field + " must not be blank");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '<' || c == '>' || c == '\n' || c == '\r' || c == '\0') {
                throw new IllegalArgumentException("the git identity " + field + " contains a forbidden character");
            }
        }
    }
}
