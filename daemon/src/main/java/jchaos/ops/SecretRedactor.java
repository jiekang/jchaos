package jchaos.ops;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Masks credentials in text before it reaches a log (architecture 11, 12): the exact values of the configured secrets,
 * their URL-encoded and Base64-encoded forms, and anything that has the shape of a GitHub token, a JWT, a PEM private key
 * or an {@code Authorization} header.
 */
public final class SecretRedactor {

    public static final String MASK = "***";

    /** Variables whose values are secrets. */
    static final List<String> SECRET_VARIABLES = List.of("GITHUB_API_KEY", "BOB_API_KEY");

    private static final int MIN_SECRET_LENGTH = 4;

    private static final List<Pattern> SHAPES = List.of(
            Pattern.compile("\\bgh[pousr]_[A-Za-z0-9]{16,}"),
            Pattern.compile("\\bgithub_pat_[A-Za-z0-9_]{16,}"),
            // a JWT: the GitHub App's signed assertion
            Pattern.compile("eyJ[\\w-]+\\.[\\w-]+\\.[\\w-]+"),
            // a PEM private key block, such as the GitHub App's key
            Pattern.compile("-----BEGIN[ A-Z0-9_-]+PRIVATE KEY-----[\\s\\S]*?-----END[ A-Z0-9_-]+PRIVATE KEY-----"),
            Pattern.compile("(?i)\\b(authorization\\s*[:=]\\s*)(?:bearer|basic|token)\\s+\\S+"),
            Pattern.compile("(?i)\\b(bearer\\s+)[A-Za-z0-9._~+/=-]{16,}"),
            Pattern.compile("(?i)(https?://)[^/\\s:@]+:[^/\\s@]+@"));

    private final List<String> secrets;

    /** @param values the exact secret values to mask; short values are ignored, they would mask ordinary words */
    public SecretRedactor(List<String> values) {
        Set<String> kept = new LinkedHashSet<>();
        for (String value : values) {
            if (value != null && value.length() >= MIN_SECRET_LENGTH) {
                kept.add(value);
                try {
                    String urlEncoded = URLEncoder.encode(value, StandardCharsets.UTF_8);
                    if (urlEncoded.length() >= MIN_SECRET_LENGTH) {
                        kept.add(urlEncoded);
                    }
                } catch (Exception ignored) {
                }
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                String b64 = Base64.getEncoder().encodeToString(bytes);
                if (b64.length() >= MIN_SECRET_LENGTH) {
                    kept.add(b64);
                }
                String b64NoPad = Base64.getEncoder().withoutPadding().encodeToString(bytes);
                if (b64NoPad.length() >= MIN_SECRET_LENGTH) {
                    kept.add(b64NoPad);
                }
                String b64Url = Base64.getUrlEncoder().encodeToString(bytes);
                if (b64Url.length() >= MIN_SECRET_LENGTH) {
                    kept.add(b64Url);
                }
                byte[] headerBytes = ("x-access-token:" + value).getBytes(StandardCharsets.UTF_8);
                String b64Header = Base64.getEncoder().encodeToString(headerBytes);
                if (b64Header.length() >= MIN_SECRET_LENGTH) {
                    kept.add(b64Header);
                }
            }
        }
        List<String> sorted = new ArrayList<>(kept);
        // longest first, so that a secret that contains another one is masked as a whole
        sorted.sort((a, b) -> Integer.compare(b.length(), a.length()));
        this.secrets = List.copyOf(sorted);
    }

    /** A redactor for the secrets in {@code environment}. */
    public static SecretRedactor forEnvironment(Map<String, String> environment) {
        List<String> values = new ArrayList<>();
        for (String name : SECRET_VARIABLES) {
            values.add(environment.get(name));
        }
        return new SecretRedactor(values);
    }

    public String redact(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = text;
        for (String secret : secrets) {
            result = result.replace(secret, MASK);
        }
        for (Pattern shape : SHAPES) {
            result = shape.matcher(result).replaceAll(match -> {
                // keep the non-secret lead-in (header name, URL scheme) so that the log stays readable
                String lead = match.groupCount() >= 1 && match.group(1) != null ? match.group(1) : "";
                String tail = match.group().endsWith("@") ? "@" : "";
                return java.util.regex.Matcher.quoteReplacement(lead + MASK + tail);
            });
        }
        return result;
    }
}
