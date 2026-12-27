package jchaos.git;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The "no credential-looking content" check of architecture 8.2 step 1, on the lines that a set of commits adds. It
 * looks for high-confidence token formats only (a loose pattern would reject legitimate JDK source that mentions
 * passwords and keys all the time), and for the exact values of the daemon's own secrets.
 */
public final class CredentialScan {

    private static final int MIN_SECRET_LENGTH = 8;

    private static final List<Pattern> TOKEN_FORMATS = List.of(
            Pattern.compile("gh[pousr]_[A-Za-z0-9]{30,}"),
            Pattern.compile("github_pat_[A-Za-z0-9_]{40,}"),
            Pattern.compile("-----BEGIN (?:[A-Z]+ )*PRIVATE KEY-----"),
            Pattern.compile("\\bAKIA[0-9A-Z]{16}\\b"),
            Pattern.compile("xox[abprs]-[A-Za-z0-9-]{20,}"),
            Pattern.compile("(?i)\\bauthorization:\\s*(?:basic|bearer)\\s+[A-Za-z0-9._~+/=-]{20,}"));

    private CredentialScan() {}

    /**
     * The first added line that looks like a credential, as a short description that does not repeat the secret, or
     * empty.
     *
     * @param secretValues the values of the daemon's secrets (values shorter than 8 characters are ignored)
     */
    public static Optional<String> find(Collection<String> addedLines, Collection<String> secretValues) {
        List<String> secrets = secretValues.stream().filter(s -> s != null && s.length() >= MIN_SECRET_LENGTH).toList();
        int number = 0;
        for (String line : addedLines) {
            number++;
            for (String secret : secrets) {
                if (line.contains(secret)) {
                    return Optional.of("added line " + number + " contains a configured secret");
                }
            }
            for (Pattern format : TOKEN_FORMATS) {
                if (format.matcher(line).find()) {
                    return Optional.of("added line " + number + " matches a credential format");
                }
            }
        }
        return Optional.empty();
    }
}
