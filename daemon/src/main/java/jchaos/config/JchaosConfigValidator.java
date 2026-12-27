package jchaos.config;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Cross-field and range checks of {@link JchaosConfig} that the binding cannot express. A missing or unparsable value
 * is already rejected by the binding. Every violation found here fails startup (architecture 10.1), and the message
 * names the offending keys only, never a value that could be a secret.
 */
public final class JchaosConfigValidator {

    private static final Pattern SLUG = Pattern.compile("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+");
    private static final Pattern NETWORK_NAME = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_.-]*");
    private static final Pattern IMAGE_TAG = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}");
    private static final Pattern TAG_PREFIX = Pattern.compile("[A-Za-z0-9._-]*");
    private static final String LABEL = "[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?";
    /**
     * An exact host name, or {@code *.} followed by at least two labels ({@code *.example.com}). A bare {@code *}, a
     * wildcard inside a label and a wildcard over a single label ({@code *.com}) would turn the egress allowlist into
     * "everything" and are refused (architecture 11, network egress).
     */
    private static final Pattern HOSTNAME =
            Pattern.compile("(" + LABEL + "(\\." + LABEL + ")*)|(\\*\\." + LABEL + "(\\." + LABEL + ")+)");

    /** The branch that holds only the jchaos system and is never a PR target (architecture 2.1). */
    static final String SYSTEM_BRANCH = "jchaos";

    private JchaosConfigValidator() {}

    /** Thrown by {@link #requireValid(JchaosConfig)}. */
    public static final class InvalidConfigException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final transient List<String> problems;

        InvalidConfigException(List<String> problems) {
            super("invalid jchaos configuration: " + String.join("; ", problems));
            this.problems = List.copyOf(problems);
        }

        public List<String> problems() {
            return problems;
        }
    }

    public static void requireValid(JchaosConfig config) {
        List<String> problems = validate(config);
        if (!problems.isEmpty()) {
            throw new InvalidConfigException(problems);
        }
    }

    /** @return one message per violation, empty when the configuration is valid */
    public static List<String> validate(JchaosConfig config) {
        List<String> p = new ArrayList<>();

        if (config.home().toString().isBlank()) {
            p.add("jchaos.home must not be empty (set JCHAOS_HOME)");
        }
        scan(config.scan(), p);
        release(config.release(), p);
        positive(config.watch().interval(), "jchaos.watch.interval", p);
        positive(config.supervisor().interval(), "jchaos.supervisor.interval", p);
        limits(config.limits(), p);
        atLeast(config.policy().stalePrDays(), 1, "jchaos.policy.stale-pr-days", p);
        timeouts(config.timeout(), p);
        retry(config.retry().backoff(), p);
        positive(config.shutdown().grace(), "jchaos.shutdown.grace", p);
        bob(config.bob(), p);
        positive(config.retention().failedWorktree(), "jchaos.retention.failed-worktree", p);
        positive(config.retention().jobLogs(), "jchaos.retention.job-logs", p);
        match(config.network().name(), NETWORK_NAME, "jchaos.network.name", p);
        proxy(config.proxy(), p);
        repo(config.repo(), p);
        match(config.image().tag(), IMAGE_TAG, "jchaos.image.tag", p);
        if (config.ci().workflow().isBlank() || config.ci().workflow().contains("/")) {
            p.add("jchaos.ci.workflow must be a workflow file name");
        }
        positive(config.ci().timeout(), "jchaos.ci.timeout", p);
        positive(config.ci().startTimeout(), "jchaos.ci.start-timeout", p);
        atLeast(config.ci().historyRuns(), 1, "jchaos.ci.history-runs", p);
        atLeast(config.ci().waiver().maxFailedJobs(), 1, "jchaos.ci.waiver.max-failed-jobs", p);
        return List.copyOf(p);
    }

    /**
     * Settings that are valid but accept more risk than the defaults. The daemon logs each at startup (architecture
     * 10.1): {@code ci.waiver.min-confidence} below {@code HIGH}.
     *
     * @return one message per warning, empty when there is none
     */
    public static List<String> warnings(JchaosConfig config) {
        return warnings(config, Map.of());
    }

    /**
     * {@link #warnings(JchaosConfig)} plus the credentials of the mode that is not selected: {@code GITHUB_API_KEY}
     * with {@code jchaos.github.auth=app}, or {@code GITHUB_APP_*} with {@code pat}. They are ignored, and an operator
     * may keep them for a rollback, so this is a warning and not an error. Names only, never values.
     *
     * @param environment the process environment
     */
    public static List<String> warnings(JchaosConfig config, Map<String, String> environment) {
        List<String> w = new ArrayList<>();
        Confidence min = config.ci().waiver().minConfidence();
        if (!min.atLeast(Confidence.HIGH)) {
            w.add("jchaos.ci.waiver.min-confidence is " + min + ", below HIGH: a CI waiver can be granted on a "
                    + min + " confidence assessment, which accepts more risk than the default");
        }
        if (config.github().auth() == GithubAuth.APP) {
            if (isSet(environment, EnvSecrets.GITHUB_API_KEY)) {
                w.add(EnvSecrets.GITHUB_API_KEY + " is set but jchaos.github.auth=app; it is ignored");
            }
        } else {
            List<String> ignored = Stream.of(
                            EnvSecrets.GITHUB_APP_CLIENT_ID,
                            EnvSecrets.GITHUB_APP_INSTALLATION_ID,
                            EnvSecrets.GITHUB_APP_PRIVATE_KEY_FILE)
                    .filter(name -> isSet(environment, name))
                    .toList();
            if (!ignored.isEmpty()) {
                w.add(String.join(", ", ignored) + (ignored.size() == 1 ? " is" : " are")
                        + " set but jchaos.github.auth=pat; " + (ignored.size() == 1 ? "it is" : "they are") + " ignored");
            }
        }
        return List.copyOf(w);
    }

    private static boolean isSet(Map<String, String> environment, String name) {
        String value = environment.get(name);
        return value != null && !value.isBlank();
    }

    private static void scan(JchaosConfig.Scan scan, List<String> p) {
        if (scan.cron().isBlank()) {
            p.add("jchaos.scan.cron must not be empty");
        }
    }

    private static void release(JchaosConfig.Release release, List<String> p) {
        try {
            ReleaseScheduleEntry.parse(release.schedule());
        } catch (IllegalArgumentException e) {
            p.add(e.getMessage());
        }
        atLeast(release.versionBumpDays(), 0, "jchaos.release.version-bump-days", p);
    }

    private static void limits(JchaosConfig.Limits l, List<String> p) {
        atLeast(l.maxContainers(), 1, "jchaos.limits.max-containers", p);
        atLeast(l.maxTriageContainers(), 1, "jchaos.limits.max-triage-containers", p);
        if (l.maxTriageContainers() > l.maxContainers()) {
            p.add("jchaos.limits.max-triage-containers must not exceed jchaos.limits.max-containers");
        }
        l.buildJobs().ifPresent(v -> atLeast(v, 1, "jchaos.limits.build-jobs", p));
        atLeast(l.memoryGb(), 1, "jchaos.limits.memory-gb", p);
        atLeast(l.pids(), 1, "jchaos.limits.pids", p);
        atLeast(l.maxOpenPrs(), 1, "jchaos.limits.max-open-prs", p);
        atLeast(l.maxAttempts(), 1, "jchaos.limits.max-attempts", p);
        atLeast(l.maxFixAttempts(), 1, "jchaos.limits.max-fix-attempts", p);
        atLeast(l.maxCiAssessments(), 0, "jchaos.limits.max-ci-assessments", p);
        atLeast(l.maxCiRetriggers(), 0, "jchaos.limits.max-ci-retriggers", p);
        atLeast(l.maxPrerequisiteDepth(), 1, "jchaos.limits.max-prerequisite-depth", p);
        atLeast(l.ccacheGb(), 1, "jchaos.limits.ccache-gb", p);
        atLeast(l.minFreeGb(), 1, "jchaos.limits.min-free-gb", p);
    }

    private static void timeouts(JchaosConfig.Timeout t, List<String> p) {
        positive(t.triage(), "jchaos.timeout.triage", p);
        positive(t.author(), "jchaos.timeout.author", p);
        positive(t.review(), "jchaos.timeout.review", p);
        positive(t.fix(), "jchaos.timeout.fix", p);
        positive(t.release(), "jchaos.timeout.release", p);
        positive(t.ciAssess(), "jchaos.timeout.ci-assess", p);
    }

    private static void retry(List<Duration> backoff, List<String> p) {
        if (backoff.isEmpty()) {
            p.add("jchaos.retry.backoff must list at least one delay");
        }
        for (Duration d : backoff) {
            if (d.isNegative()) {
                p.add("jchaos.retry.backoff must not contain a negative delay");
                break;
            }
        }
    }

    private static void bob(JchaosConfig.Bob bob, List<String> p) {
        positive(bob.outagePause(), "jchaos.bob.outage-pause", p);
        JchaosConfig.MaxTurns t = bob.maxTurns();
        atLeast(t.triage(), 1, "jchaos.bob.max-turns.triage", p);
        atLeast(t.author(), 1, "jchaos.bob.max-turns.author", p);
        atLeast(t.review(), 1, "jchaos.bob.max-turns.review", p);
        atLeast(t.fix(), 1, "jchaos.bob.max-turns.fix", p);
        atLeast(t.ciAssess(), 1, "jchaos.bob.max-turns.ci-assess", p);
        JchaosConfig.MaxCost c = bob.maxCost();
        positive(c.triage(), "jchaos.bob.max-cost.triage", p);
        positive(c.author(), "jchaos.bob.max-cost.author", p);
        positive(c.review(), "jchaos.bob.max-cost.review", p);
        positive(c.fix(), "jchaos.bob.max-cost.fix", p);
        positive(c.ciAssess(), "jchaos.bob.max-cost.ci-assess", p);
    }

    private static void proxy(JchaosConfig.Proxy proxy, List<String> p) {
        try {
            URI uri = new URI(proxy.url());
            boolean httpScheme = "http".equals(uri.getScheme()) || "https".equals(uri.getScheme());
            if (!httpScheme || uri.getHost() == null) {
                p.add("jchaos.proxy.url must be an http(s) URL with a host");
            } else if (uri.getUserInfo() != null) {
                // The URL is handed to every agent container as HTTPS_PROXY and can reach logs: no credentials in it.
                p.add("jchaos.proxy.url must not contain credentials");
            }
        } catch (URISyntaxException e) {
            p.add("jchaos.proxy.url is not a valid URL");
        }
        if (proxy.allowedHosts().isEmpty()) {
            p.add("jchaos.proxy.allowed-hosts must list at least one host");
        }
        for (String host : proxy.allowedHosts()) {
            if (!HOSTNAME.matcher(host).matches()) {
                p.add("jchaos.proxy.allowed-hosts contains an invalid host name or an over-broad wildcard");
                break;
            }
        }
    }

    private static void repo(JchaosConfig.Repo repo, List<String> p) {
        match(repo.slug(), SLUG, "jchaos.repo.slug (owner/name)", p);
        String base = repo.baseBranch();
        if (base.isBlank() || base.startsWith("-") || base.contains("..") || base.contains(" ")) {
            p.add("jchaos.repo.base-branch is not a valid branch name");
        } else if (base.equals(SYSTEM_BRANCH)) {
            p.add("jchaos.repo.base-branch must not be '" + SYSTEM_BRANCH + "'");
        }
        String prefix = repo.releaseBranchPrefix();
        if (prefix.isBlank() || !prefix.endsWith("/") || prefix.startsWith("/") || prefix.contains("..")) {
            p.add("jchaos.repo.release-branch-prefix must be a non-empty path prefix ending in '/'");
        }
        match(repo.tagPrefix().orElse(""), TAG_PREFIX, "jchaos.repo.tag-prefix", p);
    }

    private static void match(String value, Pattern pattern, String key, List<String> p) {
        if (!pattern.matcher(value).matches()) {
            p.add(key + " has an invalid format");
        }
    }

    private static void atLeast(int value, int min, String key, List<String> p) {
        if (value < min) {
            p.add(key + " must be at least " + min);
        }
    }

    private static void positive(Duration value, String key, List<String> p) {
        if (value.isZero() || value.isNegative()) {
            p.add(key + " must be positive");
        }
    }

    private static void positive(double value, String key, List<String> p) {
        if (!(value > 0)) {
            p.add(key + " must be positive");
        }
    }
}
