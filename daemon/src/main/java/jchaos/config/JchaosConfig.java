package jchaos.config;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

import jchaos.model.JobKind;

/**
 * Typed binding of {@code $JCHAOS_HOME/jchaos.properties} (architecture 10.1). Every key has the default given in the
 * table of that section. Any key can be overridden by a system property or an environment variable
 * (for example {@code JCHAOS_LIMITS_MAX_CONTAINERS}). Cross-field rules that a binding cannot express are checked by
 * {@link JchaosConfigValidator}, which fails the boot on any violation.
 *
 * <p>Secrets ({@code GITHUB_API_KEY}, {@code BOB_API_KEY}) are never part of this mapping.
 */
@ConfigMapping(prefix = "jchaos")
public interface JchaosConfig {

    /** {@code $JCHAOS_HOME}: state database, mirror, worktrees, job directories, commands, logs. */
    Path home();

    @WithDefault("stage")
    Mode mode();

    Scan scan();

    Release release();

    Watch watch();

    Supervisor supervisor();

    Limits limits();

    Policy policy();

    Timeout timeout();

    Retry retry();

    Shutdown shutdown();

    Bob bob();

    Retention retention();

    Network network();

    Proxy proxy();

    Repo repo();

    Image image();

    Ci ci();

    Github github();

    interface Github {
        /** {@code pat} (default): {@code GITHUB_API_KEY}. {@code app}: the {@code GITHUB_APP_*} variables. */
        @WithDefault("pat")
        GithubAuth auth();
    }

    interface Scan {
        /** Quartz-style cron expression in UTC. */
        @WithDefault("0 0 2 * * ?")
        String cron();

        /**
         * First-scan start date. When absent, the first scan uses 30 days before its own run and stores the result in
         * {@code sync_state} ({@code scan_since}), so it never moves afterwards.
         */
        Optional<LocalDate> since();
    }

    interface Release {
        /** Comma-separated {@code <date>=<version>} entries (architecture 5.4.1). Parsed by {@link ReleaseScheduleEntry}. */
        @WithDefault(ReleaseScheduleEntry.DEFAULT_SCHEDULE)
        String schedule();

        @WithDefault("1")
        int versionBumpDays();
    }

    interface Watch {
        @WithDefault("60s")
        Duration interval();
    }

    interface Supervisor {
        @WithDefault("5s")
        Duration interval();
    }

    interface Limits {
        @WithDefault("3")
        int maxContainers();

        @WithDefault("2")
        int maxTriageContainers();

        /** {@code make JOBS} (and {@code --cpus}) per container. Absent means cores divided by {@link #maxContainers()}. */
        OptionalInt buildJobs();

        @WithDefault("9")
        int memoryGb();

        @WithDefault("4096")
        int pids();

        @WithDefault("15")
        int maxOpenPrs();

        @WithDefault("3")
        int maxAttempts();

        @WithDefault("3")
        int maxFixAttempts();

        /** {@code ci-assess} jobs per PR (T15). Past it a failed test goes straight to T8. */
        @WithDefault("3")
        int maxCiAssessments();

        @WithDefault("2")
        int maxCiRetriggers();

        @WithDefault("5")
        int maxPrerequisiteDepth();

        @WithDefault("20")
        int ccacheGb();

        @WithDefault("40")
        int minFreeGb();
    }

    interface Policy {
        @WithDefault("14")
        int stalePrDays();
    }

    /** Wall-clock timeout of a container of each job kind (architecture 7.2). */
    interface Timeout {
        @WithDefault("15m")
        Duration triage();

        @WithDefault("90m")
        Duration author();

        @WithDefault("60m")
        Duration review();

        @WithDefault("60m")
        Duration fix();

        @WithDefault("120m")
        Duration release();

        /** The {@code ci-assess} entry of {@code timeout.<kind>}. */
        @WithDefault("30m")
        Duration ciAssess();
    }

    interface Retry {
        /** Delays before retry 1, 2, 3, ... The last delay repeats. */
        @WithDefault("5m,30m,3h")
        List<Duration> backoff();
    }

    interface Shutdown {
        @WithDefault("10m")
        Duration grace();
    }

    interface Bob {
        /** Dispatcher pause after a Bob authentication or API outage error. */
        @WithDefault("15m")
        Duration outagePause();

        /** {@code --max-turns} per agent job kind. */
        MaxTurns maxTurns();

        /** {@code --max-cost} (Bobcoins) per agent job kind. There is deliberately no global or daily cap. */
        MaxCost maxCost();
    }

    interface MaxTurns {
        @WithDefault("60")
        int triage();

        @WithDefault("300")
        int author();

        @WithDefault("150")
        int review();

        @WithDefault("200")
        int fix();

        @WithDefault("80")
        int ciAssess();
    }

    interface MaxCost {
        @WithDefault("5")
        double triage();

        @WithDefault("50")
        double author();

        @WithDefault("20")
        double review();

        @WithDefault("30")
        double fix();

        @WithDefault("8")
        double ciAssess();
    }

    interface Retention {
        /** How long the worktree, intake repository and job directory of a {@code FAILED} job are kept. */
        @WithDefault("3d")
        Duration failedWorktree();

        /** How long the job directory of a {@code SUCCEEDED} job is kept. */
        @WithDefault("14d")
        Duration jobLogs();
    }

    interface Network {
        /** Name of the internal Podman network that agent containers join. */
        @WithDefault("jchaos-agents")
        String name();
    }

    interface Proxy {
        @WithDefault("http://jchaos-proxy:3128")
        String url();

        /**
         * Hostnames the operator's proxy must allow: the Bob endpoint, the Bob login hosts and JBS. The daemon does not
         * run the proxy and uses the list only for the {@code doctor} check, which probes the exact hosts and skips the
         * wildcard entries. The Bob hosts are those of IBM's Bob firewall documentation; whether the telemetry, MCP and
         * update-check traffic of Bob needs more has not been verified.
         */
        @WithDefault("*.us-east.bob.ibm.com,api.us-east.bob.ibm.com,login.ibm.com,myibm.ibm.com,bugs.openjdk.org")
        List<String> allowedHosts();
    }

    interface Repo {
        @WithDefault("jiekang/jchaos")
        String slug();

        /** PR target, merge base, and the branch that release branches are cut from. Never {@code jchaos}. */
        @WithDefault("master")
        String baseBranch();

        @WithDefault("release/")
        String releaseBranchPrefix();

        /** Optional prefix for release tag names. The default {@code jdk-<version>-ga} is unchanged when empty. */
        Optional<String> tagPrefix();
    }

    interface Image {
        /** Agent image tag. Required: the daemon never pulls {@code latest} implicitly. */
        String tag();
    }

    interface Ci {
        /** File name of the existing OpenJDK workflow used as the build and test gate. */
        @WithDefault("main.yml")
        String workflow();

        @WithDefault("240m")
        Duration timeout();

        @WithDefault("30m")
        Duration startTimeout();

        /** How many recent completed runs on other refs are listed for each failed job name ({@code ci-history.json}). */
        @WithDefault("10")
        int historyRuns();

        /** The CI waiver (architecture 8.3.1). */
        Waiver waiver();
    }

    interface Waiver {
        /** Whether T15 launches {@code ci-assess} jobs and waivers are honoured. Read at startup only. */
        @WithDefault("true")
        boolean enabled();

        /** Lowest {@code confidence} that can grant a waiver. Anything below {@code HIGH} logs a startup warning. */
        @WithDefault("HIGH")
        Confidence minConfidence();

        /** A run with more failed test jobs than this gets no waiver (W4). */
        @WithDefault("3")
        int maxFailedJobs();
    }

    /** The configured wall-clock timeout of a job kind. */
    static Duration timeoutOf(Timeout timeout, JobKind kind) {
        return switch (kind) {
            case TRIAGE -> timeout.triage();
            case AUTHOR -> timeout.author();
            case REVIEW -> timeout.review();
            case FIX -> timeout.fix();
            case CI_ASSESS -> timeout.ciAssess();
            case RELEASE -> timeout.release();
        };
    }

    /** The {@code --max-turns} value of an agent job kind. {@code release} runs no agent and has none. */
    static int maxTurnsOf(MaxTurns turns, JobKind kind) {
        return switch (kind) {
            case TRIAGE -> turns.triage();
            case AUTHOR -> turns.author();
            case REVIEW -> turns.review();
            case FIX -> turns.fix();
            case CI_ASSESS -> turns.ciAssess();
            case RELEASE -> throw new IllegalArgumentException("release jobs run no agent");
        };
    }

    /** The {@code --max-cost} value of an agent job kind. {@code release} runs no agent and has none. */
    static double maxCostOf(MaxCost cost, JobKind kind) {
        return switch (kind) {
            case TRIAGE -> cost.triage();
            case AUTHOR -> cost.author();
            case REVIEW -> cost.review();
            case FIX -> cost.fix();
            case CI_ASSESS -> cost.ciAssess();
            case RELEASE -> throw new IllegalArgumentException("release jobs run no agent");
        };
    }

    /** {@code limits.build-jobs}, or the host core count divided by {@code limits.max-containers}, at least 1. */
    static int effectiveBuildJobs(Limits limits, int hostCores) {
        return limits.buildJobs().orElse(Math.max(1, hostCores / limits.maxContainers()));
    }
}
