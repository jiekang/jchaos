package jchaos.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.quarkus.runtime.configuration.DurationConverter;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import jchaos.model.JobKind;
import org.junit.jupiter.api.Test;

/** Table 10.1 of the architecture: every key, its default, its override, and the validation rules. */
class JchaosConfigTest {

    private static final Map<String, String> REQUIRED = Map.of(
            "jchaos.home", "/var/jchaos",
            "jchaos.image.tag", "1.0.0-bob0.9");

    private static SmallRyeConfigBuilder builder(Map<String, String> props) {
        return new SmallRyeConfigBuilder()
                .withMapping(JchaosConfig.class)
                .withConverter(Duration.class, 100, new DurationConverter())
                .withSources(new PropertiesConfigSource(props, "test", 500));
    }

    private static JchaosConfig config(Map<String, String> overrides) {
        Map<String, String> props = new HashMap<>(REQUIRED);
        props.putAll(overrides);
        return builder(props).build().getConfigMapping(JchaosConfig.class);
    }

    @Test
    void defaultsMatchSection10_1() {
        JchaosConfig c = config(Map.of());

        assertThat(c.home()).isEqualTo(Path.of("/var/jchaos"));
        assertThat(c.mode()).isEqualTo(Mode.STAGE);
        assertThat(c.scan().cron()).isEqualTo("0 0 2 * * ?");
        assertThat(c.scan().since()).isEmpty();
        assertThat(c.release().versionBumpDays()).isEqualTo(1);
        assertThat(ReleaseScheduleEntry.parse(c.release().schedule())).hasSize(10);
        assertThat(c.watch().interval()).isEqualTo(Duration.ofSeconds(60));
        assertThat(c.supervisor().interval()).isEqualTo(Duration.ofSeconds(5));

        JchaosConfig.Limits l = c.limits();
        assertThat(l.maxContainers()).isEqualTo(3);
        assertThat(l.maxTriageContainers()).isEqualTo(2);
        assertThat(l.buildJobs()).isEmpty();
        assertThat(l.memoryGb()).isEqualTo(9);
        assertThat(l.pids()).isEqualTo(4096);
        assertThat(l.maxOpenPrs()).isEqualTo(15);
        assertThat(l.maxAttempts()).isEqualTo(3);
        assertThat(l.maxFixAttempts()).isEqualTo(3);
        assertThat(l.maxCiAssessments()).isEqualTo(3);
        assertThat(l.maxCiRetriggers()).isEqualTo(2);
        assertThat(l.maxPrerequisiteDepth()).isEqualTo(5);
        assertThat(l.ccacheGb()).isEqualTo(20);
        assertThat(l.minFreeGb()).isEqualTo(40);

        assertThat(c.policy().stalePrDays()).isEqualTo(14);
        assertThat(c.retry().backoff())
                .containsExactly(Duration.ofMinutes(5), Duration.ofMinutes(30), Duration.ofHours(3));
        assertThat(c.shutdown().grace()).isEqualTo(Duration.ofMinutes(10));
        assertThat(c.bob().outagePause()).isEqualTo(Duration.ofMinutes(15));
        assertThat(c.retention().failedWorktree()).isEqualTo(Duration.ofDays(3));
        assertThat(c.retention().jobLogs()).isEqualTo(Duration.ofDays(14));
        assertThat(c.network().name()).isEqualTo("jchaos-agents");
        assertThat(c.proxy().url()).isEqualTo("http://jchaos-proxy:3128");
        assertThat(c.proxy().allowedHosts()).containsExactly(
                "*.us-east.bob.ibm.com", "api.us-east.bob.ibm.com", "login.ibm.com", "myibm.ibm.com", "bugs.openjdk.org");
        assertThat(c.repo().slug()).isEqualTo("jiekang/jchaos");
        assertThat(c.repo().baseBranch()).isEqualTo("master");
        assertThat(c.repo().releaseBranchPrefix()).isEqualTo("release/");
        assertThat(c.repo().tagPrefix()).isEmpty();
        assertThat(c.image().tag()).isEqualTo("1.0.0-bob0.9");
        assertThat(c.ci().workflow()).isEqualTo("main.yml");
        assertThat(c.ci().timeout()).isEqualTo(Duration.ofMinutes(240));
        assertThat(c.ci().startTimeout()).isEqualTo(Duration.ofMinutes(30));
        assertThat(c.ci().historyRuns()).isEqualTo(10);
        assertThat(c.ci().waiver().enabled()).isTrue();
        assertThat(c.ci().waiver().minConfidence()).isEqualTo(Confidence.HIGH);
        assertThat(c.ci().waiver().maxFailedJobs()).isEqualTo(3);
        assertThat(c.github().auth()).isEqualTo(GithubAuth.PAT);
        assertThat(c.timeout().ciAssess()).isEqualTo(Duration.ofMinutes(30));
        assertThat(c.bob().maxTurns().ciAssess()).isEqualTo(80);
        assertThat(c.bob().maxCost().ciAssess()).isEqualTo(8.0);

        assertThat(JchaosConfigValidator.validate(c)).isEmpty();
        assertThat(JchaosConfigValidator.warnings(c)).isEmpty();
    }

    @Test
    void githubAuthAcceptsPatAndAppInAnyCase() {
        assertThat(config(Map.of("jchaos.github.auth", "app")).github().auth()).isEqualTo(GithubAuth.APP);
        assertThat(config(Map.of("jchaos.github.auth", "APP")).github().auth()).isEqualTo(GithubAuth.APP);
        assertThat(config(Map.of("jchaos.github.auth", "pat")).github().auth()).isEqualTo(GithubAuth.PAT);
    }

    @Test
    void anUnknownGithubAuthFailsBinding() {
        for (String value : List.of("token", "oauth", "")) {
            Map<String, String> props = new HashMap<>(REQUIRED);
            props.put("jchaos.github.auth", value);
            assertThatThrownBy(builder(props)::build)
                    .as("github.auth '%s'", value)
                    .hasMessageContaining("jchaos.github.auth");
        }
    }

    @Test
    void ciWaiverKeysAreBoundFromTheirDocumentedNames() {
        JchaosConfig c = config(Map.ofEntries(
                Map.entry("jchaos.ci.waiver.enabled", "false"),
                Map.entry("jchaos.ci.waiver.min-confidence", "MEDIUM"),
                Map.entry("jchaos.ci.waiver.max-failed-jobs", "1"),
                Map.entry("jchaos.ci.history-runs", "4"),
                Map.entry("jchaos.limits.max-ci-assessments", "0"),
                Map.entry("jchaos.timeout.ci-assess", "10m"),
                Map.entry("jchaos.bob.max-turns.ci-assess", "20"),
                Map.entry("jchaos.bob.max-cost.ci-assess", "1.5")));

        assertThat(c.ci().waiver().enabled()).isFalse();
        assertThat(c.ci().waiver().minConfidence()).isEqualTo(Confidence.MEDIUM);
        assertThat(c.ci().waiver().maxFailedJobs()).isEqualTo(1);
        assertThat(c.ci().historyRuns()).isEqualTo(4);
        assertThat(c.limits().maxCiAssessments()).isZero();
        assertThat(c.timeout().ciAssess()).isEqualTo(Duration.ofMinutes(10));
        assertThat(c.bob().maxTurns().ciAssess()).isEqualTo(20);
        assertThat(c.bob().maxCost().ciAssess()).isEqualTo(1.5);
        assertThat(JchaosConfigValidator.validate(c)).isEmpty();
    }

    @Test
    void invalidCiWaiverValuesAreRefused() {
        JchaosConfig c = config(Map.ofEntries(
                Map.entry("jchaos.ci.waiver.max-failed-jobs", "0"),
                Map.entry("jchaos.ci.history-runs", "0"),
                Map.entry("jchaos.limits.max-ci-assessments", "-1"),
                Map.entry("jchaos.timeout.ci-assess", "0s"),
                Map.entry("jchaos.bob.max-turns.ci-assess", "0"),
                Map.entry("jchaos.bob.max-cost.ci-assess", "0")));

        assertThat(JchaosConfigValidator.validate(c)).containsExactlyInAnyOrder(
                "jchaos.ci.waiver.max-failed-jobs must be at least 1",
                "jchaos.ci.history-runs must be at least 1",
                "jchaos.limits.max-ci-assessments must be at least 0",
                "jchaos.timeout.ci-assess must be positive",
                "jchaos.bob.max-turns.ci-assess must be at least 1",
                "jchaos.bob.max-cost.ci-assess must be positive");
    }

    @Test
    void anUnknownMinConfidenceFailsBinding() {
        for (String value : List.of("SEVERE", "NONE", "")) {
            Map<String, String> props = new HashMap<>(REQUIRED);
            props.put("jchaos.ci.waiver.min-confidence", value);
            assertThatThrownBy(builder(props)::build)
                    .as("min-confidence '%s'", value)
                    .hasMessageContaining("jchaos.ci.waiver.min-confidence");
        }
    }

    @Test
    void confidenceLevelsAreOrdered() {
        assertThat(Confidence.HIGH.atLeast(Confidence.HIGH)).isTrue();
        assertThat(Confidence.HIGH.atLeast(Confidence.LOW)).isTrue();
        assertThat(Confidence.MEDIUM.atLeast(Confidence.HIGH)).isFalse();
        assertThat(Confidence.LOW.atLeast(Confidence.MEDIUM)).isFalse();
    }

    @Test
    void onlyAMinConfidenceBelowHighHasAWarning() {
        assertThat(JchaosConfigValidator.warnings(config(Map.of("jchaos.ci.waiver.min-confidence", "HIGH")))).isEmpty();
        for (String level : List.of("MEDIUM", "LOW")) {
            assertThat(JchaosConfigValidator.warnings(config(Map.of("jchaos.ci.waiver.min-confidence", level))))
                    .hasSize(1)
                    .allSatisfy(w -> assertThat(w).contains("jchaos.ci.waiver.min-confidence").contains(level));
        }
    }

    @Test
    void perKindTimeoutsAndBobCapsMatchSection10_1() {
        JchaosConfig c = config(Map.of());

        assertThat(JchaosConfig.timeoutOf(c.timeout(), JobKind.TRIAGE)).isEqualTo(Duration.ofMinutes(15));
        assertThat(JchaosConfig.timeoutOf(c.timeout(), JobKind.REVIEW)).isEqualTo(Duration.ofMinutes(60));
        assertThat(JchaosConfig.timeoutOf(c.timeout(), JobKind.FIX)).isEqualTo(Duration.ofMinutes(60));
        assertThat(JchaosConfig.timeoutOf(c.timeout(), JobKind.AUTHOR)).isEqualTo(Duration.ofMinutes(90));
        assertThat(JchaosConfig.timeoutOf(c.timeout(), JobKind.CI_ASSESS)).isEqualTo(Duration.ofMinutes(30));
        assertThat(JchaosConfig.timeoutOf(c.timeout(), JobKind.RELEASE)).isEqualTo(Duration.ofMinutes(120));

        assertThat(JchaosConfig.maxTurnsOf(c.bob().maxTurns(), JobKind.TRIAGE)).isEqualTo(60);
        assertThat(JchaosConfig.maxTurnsOf(c.bob().maxTurns(), JobKind.REVIEW)).isEqualTo(150);
        assertThat(JchaosConfig.maxTurnsOf(c.bob().maxTurns(), JobKind.FIX)).isEqualTo(200);
        assertThat(JchaosConfig.maxTurnsOf(c.bob().maxTurns(), JobKind.AUTHOR)).isEqualTo(300);
        assertThat(JchaosConfig.maxTurnsOf(c.bob().maxTurns(), JobKind.CI_ASSESS)).isEqualTo(80);
        assertThat(JchaosConfig.maxCostOf(c.bob().maxCost(), JobKind.TRIAGE)).isEqualTo(5.0);
        assertThat(JchaosConfig.maxCostOf(c.bob().maxCost(), JobKind.REVIEW)).isEqualTo(20.0);
        assertThat(JchaosConfig.maxCostOf(c.bob().maxCost(), JobKind.FIX)).isEqualTo(30.0);
        assertThat(JchaosConfig.maxCostOf(c.bob().maxCost(), JobKind.AUTHOR)).isEqualTo(50.0);
        assertThat(JchaosConfig.maxCostOf(c.bob().maxCost(), JobKind.CI_ASSESS)).isEqualTo(8.0);

        assertThatThrownBy(() -> JchaosConfig.maxTurnsOf(c.bob().maxTurns(), JobKind.RELEASE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JchaosConfig.maxCostOf(c.bob().maxCost(), JobKind.RELEASE))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void buildJobsDefaultsToCoresDividedByMaxContainers() {
        JchaosConfig defaults = config(Map.of());
        assertThat(JchaosConfig.effectiveBuildJobs(defaults.limits(), 16)).isEqualTo(5);
        assertThat(JchaosConfig.effectiveBuildJobs(defaults.limits(), 2)).isEqualTo(1);

        JchaosConfig explicit = config(Map.of("jchaos.limits.build-jobs", "7"));
        assertThat(JchaosConfig.effectiveBuildJobs(explicit.limits(), 16)).isEqualTo(7);
    }

    @Test
    void overridesAreBound() {
        JchaosConfig c = config(Map.ofEntries(
                Map.entry("jchaos.mode", "production"),
                Map.entry("jchaos.scan.since", "2026-11-01"),
                Map.entry("jchaos.limits.max-containers", "2"),
                Map.entry("jchaos.retry.backoff", "1m,2m"),
                Map.entry("jchaos.timeout.triage", "20m"),
                Map.entry("jchaos.retention.failed-worktree", "1d"),
                Map.entry("jchaos.retention.job-logs", "2d"),
                Map.entry("jchaos.bob.max-cost.triage", "2.5"),
                Map.entry("jchaos.repo.tag-prefix", "x-")));

        assertThat(c.mode()).isEqualTo(Mode.PRODUCTION);
        assertThat(c.scan().since()).contains(LocalDate.of(2026, 11, 1));
        assertThat(c.limits().maxContainers()).isEqualTo(2);
        assertThat(c.retry().backoff()).containsExactly(Duration.ofMinutes(1), Duration.ofMinutes(2));
        assertThat(c.timeout().triage()).isEqualTo(Duration.ofMinutes(20));
        assertThat(c.retention().failedWorktree()).isEqualTo(Duration.ofDays(1));
        assertThat(c.retention().jobLogs()).isEqualTo(Duration.ofDays(2));
        assertThat(c.bob().maxCost().triage()).isEqualTo(2.5);
        assertThat(c.repo().tagPrefix()).contains("x-");
    }

    @Test
    void missingRequiredKeysFailBinding() {
        SmallRyeConfigBuilder noImageTag = builder(Map.of("jchaos.home", "/x"));
        assertThatThrownBy(noImageTag::build).hasMessageContaining("jchaos.image.tag");

        SmallRyeConfigBuilder noHome = builder(Map.of("jchaos.image.tag", "t"));
        assertThatThrownBy(noHome::build).hasMessageContaining("jchaos.home");
    }

    @Test
    void invalidModeFailsBinding() {
        Map<String, String> props = new HashMap<>(REQUIRED);
        props.put("jchaos.mode", "yolo");
        assertThatThrownBy(builder(props)::build).hasMessageContaining("jchaos.mode");
    }

    @Test
    void invalidValuesAreRejectedByTheValidator() {
        JchaosConfig c = config(Map.ofEntries(
                Map.entry("jchaos.limits.max-containers", "0"),
                Map.entry("jchaos.limits.max-triage-containers", "5"),
                Map.entry("jchaos.timeout.triage", "0s"),
                Map.entry("jchaos.retention.job-logs", "0s"),
                Map.entry("jchaos.repo.base-branch", "jchaos"),
                Map.entry("jchaos.repo.slug", "not a slug"),
                Map.entry("jchaos.repo.release-branch-prefix", "release"),
                Map.entry("jchaos.proxy.url", "ftp://x"),
                Map.entry("jchaos.bob.max-cost.fix", "0"),
                Map.entry("jchaos.release.schedule", "2027-02-16=11.0.35,2027-01-19=11.0.34")));

        List<String> problems = JchaosConfigValidator.validate(c);

        assertThat(problems).anyMatch(s -> s.contains("jchaos.limits.max-containers must be at least 1"));
        assertThat(problems).anyMatch(s -> s.contains("max-triage-containers must not exceed"));
        assertThat(problems).anyMatch(s -> s.contains("jchaos.timeout.triage must be positive"));
        assertThat(problems).anyMatch(s -> s.contains("jchaos.retention.job-logs must be positive"));
        assertThat(problems).anyMatch(s -> s.contains("jchaos.repo.base-branch must not be 'jchaos'"));
        assertThat(problems).anyMatch(s -> s.contains("jchaos.repo.slug"));
        assertThat(problems).anyMatch(s -> s.contains("jchaos.repo.release-branch-prefix"));
        assertThat(problems).anyMatch(s -> s.contains("jchaos.proxy.url"));
        assertThat(problems).anyMatch(s -> s.contains("jchaos.bob.max-cost.fix must be positive"));
        assertThat(problems).anyMatch(s -> s.contains("ascending date order"));
        assertThatThrownBy(() -> JchaosConfigValidator.requireValid(c))
                .isInstanceOf(JchaosConfigValidator.InvalidConfigException.class)
                .hasMessageStartingWith("invalid jchaos configuration");
    }

    @Test
    void allowedHostsAcceptExactNamesAndWildcardsOverAtLeastTwoLabels() {
        JchaosConfig c = config(Map.of("jchaos.proxy.allowed-hosts", "api.example.com,*.example.com,*.example.co.uk,localhost"));

        assertThat(JchaosConfigValidator.validate(c)).isEmpty();
    }

    @Test
    void allowedHostsRefuseWildcardsThatWouldOpenTheEgressAllowlist() {
        for (String host : List.of("*", "*.com", "**", "*.*", "a.*.com", "ex*.com", "*example.com", ".example.com", "a..b")) {
            JchaosConfig c = config(Map.of("jchaos.proxy.allowed-hosts", "api.example.com," + host));

            assertThat(JchaosConfigValidator.validate(c))
                    .as("allowed host '%s'", host)
                    .anyMatch(s -> s.contains("jchaos.proxy.allowed-hosts"));
        }
    }

    @Test
    void proxyUrlMustNotCarryCredentials() {
        JchaosConfig c = config(Map.of("jchaos.proxy.url", "http://user:secret@jchaos-proxy:3128"));

        List<String> problems = JchaosConfigValidator.validate(c);

        assertThat(problems).containsExactly("jchaos.proxy.url must not contain credentials");
        assertThat(String.join(";", problems)).doesNotContain("secret");
    }

    @Test
    void singleBackoffDelayIsValid() {
        JchaosConfig c = config(Map.of("jchaos.retry.backoff", "5m"));
        assertThat(JchaosConfigValidator.validate(c)).isEmpty();
    }
}
