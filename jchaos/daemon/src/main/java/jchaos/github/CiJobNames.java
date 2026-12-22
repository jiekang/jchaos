package jchaos.github;

/**
 * Classifies GitHub Actions job names as build or test jobs.
 *
 * <p>A job is named either {@code build-*} / {@code test-*}, or, when the workflow calls a reusable workflow, by
 * GitHub as {@code <caller name> / <job name>}, for example {@code macos-x64 / build (debug)} or
 * {@code linux-x64 / test (hs/tier1 gc)}.
 */
public final class CiJobNames {

    private static final String SEPARATOR = " / ";

    private CiJobNames() {}

    public static boolean isBuild(String name) {
        return is(name, "build");
    }

    public static boolean isTest(String name) {
        return is(name, "test");
    }

    private static boolean is(String name, String kind) {
        if (name.startsWith(kind + "-")) {
            return true;
        }
        int separator = name.indexOf(SEPARATOR);
        String job = separator < 0 ? name : name.substring(separator + SEPARATOR.length());
        return job.equals(kind) || job.startsWith(kind + " (");
    }
}
