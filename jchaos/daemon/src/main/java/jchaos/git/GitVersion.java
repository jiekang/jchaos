package jchaos.git;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A {@code git} release number, compared on its first three components. */
public record GitVersion(int major, int minor, int patch) implements Comparable<GitVersion> {

    private static final Pattern OUTPUT = Pattern.compile("^git version (\\d+)\\.(\\d+)(?:\\.(\\d+))?");

    /** Parses the output of {@code git --version}, for example {@code git version 2.56.1}. */
    public static Optional<GitVersion> parse(String output) {
        Matcher matcher = OUTPUT.matcher(output.strip());
        if (!matcher.find()) {
            return Optional.empty();
        }
        int patch = matcher.group(3) == null ? 0 : Integer.parseInt(matcher.group(3));
        return Optional.of(new GitVersion(Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)), patch));
    }

    @Override
    public int compareTo(GitVersion other) {
        int byMajor = Integer.compare(major, other.major);
        if (byMajor != 0) {
            return byMajor;
        }
        int byMinor = Integer.compare(minor, other.minor);
        return byMinor != 0 ? byMinor : Integer.compare(patch, other.patch);
    }

    public boolean atLeast(GitVersion minimum) {
        return compareTo(minimum) >= 0;
    }

    @Override
    public String toString() {
        return major + "." + minor + "." + patch;
    }
}
