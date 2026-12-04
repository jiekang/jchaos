package jchaos.release.bump;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses and edits {@code make/autoconf/version-numbers} (architecture 5.4.2).
 */
public final class VersionNumbers {

    public static final String PATH = "make/autoconf/version-numbers";

    private static final Pattern FEATURE_PATTERN = Pattern.compile("^\\s*DEFAULT_VERSION_FEATURE\\s*=\\s*(\\S+)", Pattern.MULTILINE);
    private static final Pattern INTERIM_PATTERN = Pattern.compile("^\\s*DEFAULT_VERSION_INTERIM\\s*=\\s*(\\S+)", Pattern.MULTILINE);
    private static final Pattern UPDATE_PATTERN = Pattern.compile("^\\s*DEFAULT_VERSION_UPDATE\\s*=\\s*(\\S+)", Pattern.MULTILINE);
    private static final Pattern DATE_PATTERN = Pattern.compile("^\\s*DEFAULT_VERSION_DATE\\s*=\\s*(\\S+)", Pattern.MULTILINE);

    private final String feature;
    private final String interim;
    private final String update;
    private final String date;

    public VersionNumbers(String feature, String interim, String update, String date) {
        this.feature = feature;
        this.interim = interim;
        this.update = update;
        this.date = date;
    }

    public String feature() {
        return feature;
    }

    public String interim() {
        return interim;
    }

    public String update() {
        return update;
    }

    public String date() {
        return date;
    }

    public static Optional<VersionNumbers> parse(String content) {
        if (content == null) {
            return Optional.empty();
        }
        Matcher feat = FEATURE_PATTERN.matcher(content);
        Matcher inter = INTERIM_PATTERN.matcher(content);
        Matcher upd = UPDATE_PATTERN.matcher(content);
        Matcher dt = DATE_PATTERN.matcher(content);

        if (!feat.find() || !inter.find() || !upd.find() || !dt.find()) {
            return Optional.empty();
        }
        return Optional.of(new VersionNumbers(
                feat.group(1).trim(),
                inter.group(1).trim(),
                upd.group(1).trim(),
                dt.group(1).trim()
        ));
    }

    /**
     * Checks if the content already has the expected update number and date.
     */
    public static boolean matches(String content, String expectedUpdate, String expectedDate) {
        Optional<VersionNumbers> parsed = parse(content);
        if (parsed.isEmpty()) {
            return false;
        }
        VersionNumbers vn = parsed.get();
        return expectedUpdate.equals(vn.update()) && expectedDate.equals(vn.date());
    }

    /**
     * Replaces DEFAULT_VERSION_UPDATE and DEFAULT_VERSION_DATE in the given content.
     */
    public static String updateContent(String content, String newUpdate, String newDate) {
        String res = UPDATE_PATTERN.matcher(content).replaceFirst("DEFAULT_VERSION_UPDATE=" + newUpdate);
        return DATE_PATTERN.matcher(res).replaceFirst("DEFAULT_VERSION_DATE=" + newDate);
    }

    /**
     * Extracts update number from full version string (e.g. "11.0.35" -> "35").
     */
    public static String extractUpdate(String version) {
        String[] parts = version.split("\\.");
        if (parts.length >= 3) {
            return parts[2];
        }
        return version;
    }
}
