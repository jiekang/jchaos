package jchaos.publish;

import java.util.regex.Pattern;

/**
 * Sanitizes untrusted text (commit messages, summaries, agent notes) before it is rendered into GitHub issue bodies,
 * PR descriptions, comments, or daily reports (architecture 3.5, 4.2, 11).
 *
 * <p>Prevents:
 * <ul>
 *   <li>Unwanted user/team notifications by neutralizing {@code @mentions} (e.g. {@code @user} -> {@code @&#8203;user}).</li>
 *   <li>Accidental issue linking/cross-referencing by neutralizing {@code #123} references.</li>
 *   <li>Machine-readable marker injection by neutralizing embedded {@code <!-- jchaos:v1 ... -->} or {@code <!-- jchaos:...} markers.</li>
 * </ul>
 */
public final class TextSanitizer {

    private static final Pattern MENTION = Pattern.compile("(?<=^|[^a-zA-Z0-9_])@([a-zA-Z0-9_-]+)");
    private static final Pattern ISSUE_REF = Pattern.compile("(?<=^|[^a-zA-Z0-9_])#([0-9]+)");
    private static final Pattern MARKER = Pattern.compile("<!--\\s*jchaos:", Pattern.CASE_INSENSITIVE);

    private TextSanitizer() {}

    /**
     * Sanitizes untrusted input text. Returns {@code null} if {@code text} is null.
     */
    public static String sanitize(String text) {
        if (text == null) {
            return null;
        }
        String sanitized = MARKER.matcher(text).replaceAll("&lt;!-- jchaos:");
        sanitized = MENTION.matcher(sanitized).replaceAll("@\u200B$1");
        sanitized = ISSUE_REF.matcher(sanitized).replaceAll("#\u200B$1");
        return sanitized;
    }
}
