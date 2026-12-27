package jchaos.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import jchaos.config.EnvSecrets;
import jchaos.config.GithubAuth;
import jchaos.github.GitHubAuthException;
import jchaos.github.GitHubCredentials;
import jchaos.github.GitHubUnavailableException;
import jchaos.github.PatCredentials;
import jchaos.github.RateLimitedException;
import jchaos.fakes.TestConfig;
import jchaos.store.SqliteStateStore;
import jchaos.store.StoreBeans;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DoctorChecksTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path home;

    @Test
    void databaseCheckIsSkippedUntilTheDatabaseExists() {
        DoctorCheck.Result result = new DatabaseIntegrityCheck(TestConfig.of(home)).run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.SKIPPED);
    }

    @Test
    void databaseCheckPassesOnAFreshDatabase() {
        SqliteStateStore.open(home.resolve(StoreBeans.DATABASE_FILE), CLOCK).close();

        DoctorCheck.Result result = new DatabaseIntegrityCheck(TestConfig.of(home)).run();

        assertThat(result).isEqualTo(DoctorCheck.Result.pass("integrity_check ok"));
    }

    @Test
    void databaseCheckFailsOnAFileThatIsNotADatabase() throws Exception {
        Files.writeString(home.resolve(StoreBeans.DATABASE_FILE), "this is not a database, only text");

        DoctorCheck.Result result = new DatabaseIntegrityCheck(TestConfig.of(home)).run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.FAIL);
    }

    @Test
    void diskCheckComparesFreeSpaceWithTheLimit() {
        DiskSpaceCheck enough = new DiskSpaceCheck(TestConfig.of(home, Map.of("jchaos.limits.min-free-gb", "0")));
        DiskSpaceCheck tooMuch =
                new DiskSpaceCheck(TestConfig.of(home, Map.of("jchaos.limits.min-free-gb", String.valueOf(Integer.MAX_VALUE))));

        assertThat(enough.run().status()).isEqualTo(DoctorCheck.Status.PASS);
        assertThat(tooMuch.run().status()).isEqualTo(DoctorCheck.Status.FAIL);
    }

    @Test
    void diskCheckFailsWhenTheHomeDoesNotExist() {
        DoctorCheck.Result result = new DiskSpaceCheck(TestConfig.of(home.resolve("missing"))).run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.FAIL);
    }

    @Test
    void ciWaiverCheckShowsTheKeysAndFlagsAMinConfidenceBelowHigh() {
        DoctorCheck.Result defaults = new CiWaiverCheck(TestConfig.of(home)).run();
        DoctorCheck.Result medium =
                new CiWaiverCheck(TestConfig.of(home, Map.of("jchaos.ci.waiver.min-confidence", "MEDIUM"))).run();

        assertThat(defaults.status()).isEqualTo(DoctorCheck.Status.PASS);
        assertThat(defaults.message())
                .isEqualTo("ci.waiver.enabled=true, ci.waiver.min-confidence=HIGH, ci.waiver.max-failed-jobs=3, "
                        + "ci.history-runs=10, limits.max-ci-assessments=3, timeout.ci-assess=PT30M, "
                        + "bob.max-turns.ci-assess=80, bob.max-cost.ci-assess=8.0");
        assertThat(medium.status()).isEqualTo(DoctorCheck.Status.PASS);
        assertThat(medium.message()).contains("ci.waiver.min-confidence=MEDIUM").contains("warning");
    }

    @Test
    void permissionsCheckPassesOnAPrivateHomeWithTheFilesTheDaemonCreates() {
        SqliteStateStore.open(home.resolve(StoreBeans.DATABASE_FILE), CLOCK).close();

        DoctorCheck.Result result = new PermissionsCheck(TestConfig.of(home)).run();

        assertThat(result).isEqualTo(DoctorCheck.Result.pass("owner only"));
    }

    @Test
    void permissionsCheckFailsOnALooseHomeAndLooseFilesAndNamesThem() throws Exception {
        Path database = home.resolve(StoreBeans.DATABASE_FILE);
        SqliteStateStore.open(database, CLOCK).close();
        Files.setPosixFilePermissions(database, PosixFilePermissions.fromString("rw-r-----"));
        Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwxr-xr-x"));

        DoctorCheck.Result result = new PermissionsCheck(TestConfig.of(home)).run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(result.message()).contains("the home directory").contains(StoreBeans.DATABASE_FILE);
        assertThat(result.message()).doesNotContain(home.toString());
    }

    @Test
    void permissionsCheckIsSkippedWhenTheHomeDoesNotExistYet() {
        DoctorCheck.Result result = new PermissionsCheck(TestConfig.of(home.resolve("missing"))).run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.SKIPPED);
    }

    @Test
    void permissionsCheckFailsOnALooseAppKeyFileAndPassesOnAPrivateOne() throws Exception {
        Path keyDir = Files.createTempDirectory(home, "keys");
        Path key = Files.writeString(keyDir.resolve("github-app.pem"), "not a real key");
        EnvSecrets secrets = new EnvSecrets(Map.of("GITHUB_APP_PRIVATE_KEY_FILE", key.toString()), GithubAuth.APP);

        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
        DoctorCheck.Result owner = new PermissionsCheck(TestConfig.of(home), secrets).run();
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-r--r--"));
        DoctorCheck.Result loose = new PermissionsCheck(TestConfig.of(home), secrets).run();

        assertThat(owner).isEqualTo(DoctorCheck.Result.pass("owner only"));
        assertThat(loose.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(loose.message()).contains("GITHUB_APP_PRIVATE_KEY_FILE").doesNotContain(key.toString());
    }

    @Test
    void permissionsCheckIgnoresAnUnsetOrMissingAppKeyFile() {
        EnvSecrets missing =
                new EnvSecrets(Map.of("GITHUB_APP_PRIVATE_KEY_FILE", home.resolve("absent.pem").toString()), GithubAuth.APP);

        assertThat(new PermissionsCheck(TestConfig.of(home), new EnvSecrets(Map.of())).run().status())
                .isEqualTo(DoctorCheck.Status.PASS);
        assertThat(new PermissionsCheck(TestConfig.of(home), missing).run().status()).isEqualTo(DoctorCheck.Status.PASS);
    }

    @Test
    void credentialsCheckNamesVariablesButNeverValues() {
        String key = "ghp_0123456789abcdefghij";

        DoctorCheck.Result missing =
                new CredentialsCheck(new EnvSecrets(Map.of("GITHUB_API_KEY", key)), GithubAuth.PAT).run();
        DoctorCheck.Result ok = new CredentialsCheck(
                        new EnvSecrets(Map.of("GITHUB_API_KEY", key, "BOB_API_KEY", "bob-key-value-1234")), GithubAuth.PAT)
                .run();

        assertThat(missing.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(missing.message()).contains("BOB_API_KEY").doesNotContain(key);
        assertThat(ok).isEqualTo(DoctorCheck.Result.pass("GITHUB_API_KEY and BOB_API_KEY are set"));
    }

    @Test
    void credentialsCheckInAppModeNeedsTheAppVariablesAndNotThePat() {
        Map<String, String> complete = Map.of(
                "GITHUB_APP_CLIENT_ID", "Iv23liTestClientId",
                "GITHUB_APP_PRIVATE_KEY_FILE", "/home/u/.config/jchaos/github-app.pem",
                "BOB_API_KEY", "bob-key-value-1234");
        Map<String, String> onlyPat = Map.of("GITHUB_API_KEY", "ghp_0123456789abcdefghij", "BOB_API_KEY", "bob-key-value-1234");

        DoctorCheck.Result ok = new CredentialsCheck(new EnvSecrets(complete, GithubAuth.APP), GithubAuth.APP).run();
        DoctorCheck.Result missing = new CredentialsCheck(new EnvSecrets(onlyPat, GithubAuth.APP), GithubAuth.APP).run();

        assertThat(ok).isEqualTo(DoctorCheck.Result.pass("GitHub App credentials and BOB_API_KEY are set"));
        assertThat(missing.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(missing.message())
                .contains("GITHUB_APP_CLIENT_ID")
                .contains("GITHUB_APP_PRIVATE_KEY_FILE")
                .doesNotContain("ghp_0123456789abcdefghij");
    }

    @Test
    void credentialsCheckTakesTheModeFromTheConfiguration() {
        Map<String, String> env = Map.of("GITHUB_API_KEY", "ghp_0123456789abcdefghij", "BOB_API_KEY", "bob-key-value-1234");

        DoctorCheck.Result pat = new CredentialsCheck(new EnvSecrets(env), TestConfig.of(home)).run();
        DoctorCheck.Result app = new CredentialsCheck(
                        new EnvSecrets(env, GithubAuth.APP), TestConfig.of(home, Map.of("jchaos.github.auth", "app")))
                .run();

        assertThat(pat.status()).isEqualTo(DoctorCheck.Status.PASS);
        assertThat(app.status()).isEqualTo(DoctorCheck.Status.FAIL);
    }

    @Test
    void tokenScopesCheckFailsWhenApiKeyMissing() {
        TokenScopesCheck check = new TokenScopesCheck(null, new EnvSecrets(Map.of()));
        assertThat(check.name()).isEqualTo("token scopes");
        assertThat(check.run().status()).isEqualTo(DoctorCheck.Status.FAIL);
    }

    @Test
    void tokenScopesCheckIsSkippedInAppMode() {
        TokenScopesCheck check = new TokenScopesCheck(new jchaos.fakes.RecordingGitHubGateway(), app());

        assertThat(check.run().status()).isEqualTo(DoctorCheck.Status.SKIPPED);
    }

    // ---- github app

    private static final Map<String, String> APP_PERMISSIONS = Map.of(
            "contents", "write", "pull_requests", "write", "issues", "write", "actions", "write", "metadata", "read");

    /** A GitHub App credential that never calls GitHub: {@code token()} runs {@code onToken}. */
    private static GitHubCredentials app(Runnable onToken) {
        return new GitHubCredentials() {
            @Override
            public String token() {
                onToken.run();
                return "ghs_0123456789abcdefABCDEF";
            }

            @Override
            public void invalidate() {}

            @Override
            public Kind kind() {
                return Kind.APP;
            }

            @Override
            public Optional<String> botLogin() {
                return Optional.of("jchaos-app[bot]");
            }

            @Override
            public Optional<BotUser> botUser() {
                return Optional.empty();
            }

            @Override
            public Optional<Installation> installation() {
                return Optional.empty();
            }

            @Override
            public List<String> secretValues() {
                return List.of();
            }
        };
    }

    private static GitHubCredentials app() {
        return app(() -> {});
    }

    private jchaos.fakes.RecordingGitHubGateway installation(String selection, Map<String, String> permissions) {
        jchaos.fakes.RecordingGitHubGateway gateway = new jchaos.fakes.RecordingGitHubGateway();
        gateway.installationRepositorySelection = Optional.of(selection);
        gateway.installationPermissions = Optional.of(permissions);
        return gateway;
    }

    private AppPermissionsCheck appCheck(jchaos.fakes.RecordingGitHubGateway gateway) {
        return new AppPermissionsCheck(gateway, app(), TestConfig.of(home, Map.of("jchaos.repo.slug", "jiekang/jchaos")));
    }

    @Test
    void appPermissionsCheckPassesOnTheExactPermissionsOfASelectedInstallation() {
        AppPermissionsCheck check = appCheck(installation("selected", APP_PERMISSIONS));

        DoctorCheck.Result result = check.run();

        assertThat(check.name()).isEqualTo("github app");
        assertThat(result.status()).isEqualTo(DoctorCheck.Status.PASS);
        assertThat(result.message())
                .contains("jiekang/jchaos")
                .contains("contents:write")
                .contains("metadata:read")
                .doesNotContain("ghs_");
    }

    @Test
    void appPermissionsCheckFailsOnAMissingOrWeakerPermission() {
        Map<String, String> missing = new java.util.HashMap<>(APP_PERMISSIONS);
        missing.remove("actions");
        Map<String, String> weaker = new java.util.HashMap<>(APP_PERMISSIONS);
        weaker.put("contents", "read");

        DoctorCheck.Result noActions = appCheck(installation("selected", missing)).run();
        DoctorCheck.Result readOnly = appCheck(installation("selected", weaker)).run();

        assertThat(noActions.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(noActions.message()).contains("missing permissions: actions:write");
        assertThat(readOnly.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(readOnly.message()).contains("missing permissions: contents:write");
    }

    @Test
    void appPermissionsCheckFailsOnAnyProhibitedPermission() {
        Map<String, String> extra = new java.util.HashMap<>(APP_PERMISSIONS);
        extra.put("workflows", "write");
        extra.put("administration", "write");
        extra.put("organization_administration", "read");
        extra.put("repository_hooks", "write");
        extra.put("members", "read");

        DoctorCheck.Result result = appCheck(installation("selected", extra)).run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(result.message())
                .contains("prohibited permissions: administration, members, organization_administration, repository_hooks, workflows");
    }

    @Test
    void appPermissionsCheckFailsWhenTheInstallationCoversAllRepositories() {
        DoctorCheck.Result result = appCheck(installation("all", APP_PERMISSIONS)).run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(result.message()).contains("repository_selection=all").contains("jiekang/jchaos");
    }

    @Test
    void appPermissionsCheckIsSkippedForAPersonalAccessToken() {
        AppPermissionsCheck check = new AppPermissionsCheck(
                new jchaos.fakes.RecordingGitHubGateway(),
                new PatCredentials(new EnvSecrets(Map.of("GITHUB_API_KEY", "ghp_0123456789abcdefghij"))),
                TestConfig.of(home));

        assertThat(check.run().status()).isEqualTo(DoctorCheck.Status.SKIPPED);
    }

    @Test
    void appPermissionsCheckFailsWhenTheAppIsNotInstalledOrTheKeyIsRejected() {
        jchaos.fakes.RecordingGitHubGateway uninstalled = new jchaos.fakes.RecordingGitHubGateway() {
            @Override
            public Optional<String> installationRepositorySelection() {
                throw new GitHubAuthException("GitHub rejected the App credentials (HTTP 404: Not Found)");
            }
        };

        DoctorCheck.Result result = appCheck(uninstalled).run();
        DoctorCheck.Result noKey = new AppPermissionsCheck(
                        installation("selected", APP_PERMISSIONS),
                        app(() -> {
                            throw new GitHubAuthException("GitHub rejected the App credentials (HTTP 401)");
                        }),
                        TestConfig.of(home))
                .run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(result.message()).contains("HTTP 404");
        assertThat(noKey.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(noKey.message()).contains("HTTP 401");
    }

    @Test
    void appPermissionsCheckIsSkippedNotFailedWhenGitHubIsUnreachableOrRateLimited() {
        jchaos.fakes.RecordingGitHubGateway unreachable = new jchaos.fakes.RecordingGitHubGateway() {
            @Override
            public Optional<String> installationRepositorySelection() {
                throw new GitHubUnavailableException("GitHub server error: HTTP 503", null);
            }
        };
        AppPermissionsCheck rateLimited = new AppPermissionsCheck(
                installation("selected", APP_PERMISSIONS),
                app(() -> {
                    throw new RateLimitedException(Instant.parse("2026-01-01T01:00:00Z"));
                }),
                TestConfig.of(home));

        assertThat(appCheck(unreachable).run().status()).isEqualTo(DoctorCheck.Status.SKIPPED);
        assertThat(rateLimited.run().status()).isEqualTo(DoctorCheck.Status.SKIPPED);
    }

    @Test
    void appPermissionsCheckFailsWhenGitHubReportsNoInstallation() {
        DoctorCheck.Result result = appCheck(new jchaos.fakes.RecordingGitHubGateway()).run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.FAIL);
    }

    @Test
    void clockSkewAndLabelsChecksMintTheAppTokenFirstAndTreatAnOutageLikeAnyOther() {
        GitHubCredentials down = app(() -> {
            throw new GitHubUnavailableException("GitHub server error: HTTP 503", null);
        });
        GitHubCredentials rejected = app(() -> {
            throw new GitHubAuthException("GitHub rejected the App credentials (HTTP 401)");
        });
        jchaos.fakes.RecordingGitHubGateway gateway = new jchaos.fakes.RecordingGitHubGateway();

        assertThat(new ClockSkewCheck(gateway, down, CLOCK).run().status()).isEqualTo(DoctorCheck.Status.SKIPPED);
        assertThat(new ClockSkewCheck(gateway, rejected, CLOCK).run().status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(new LabelsCheck(gateway, down).run().status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(new LabelsCheck(gateway, rejected).run().status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(new LabelsCheck(gateway, app()).run().status()).isEqualTo(DoctorCheck.Status.PASS);
        assertThat(new ClockSkewCheck(gateway, app(), CLOCK).run().status()).isNotEqualTo(DoctorCheck.Status.SKIPPED);
    }

    @Test
    void clockSkewCheckFailsWhenApiKeyMissing() {
        ClockSkewCheck check = new ClockSkewCheck(null, new EnvSecrets(Map.of()), CLOCK);
        assertThat(check.run().status()).isEqualTo(DoctorCheck.Status.FAIL);
    }

    @Test
    void labelsCheckFailsWhenRequiredLabelIsMissing() {
        jchaos.fakes.RecordingGitHubGateway gateway = new jchaos.fakes.RecordingGitHubGateway();
        gateway.removeLabel("ci:safe-to-merge");
        EnvSecrets secrets = new EnvSecrets(Map.of("GITHUB_API_KEY", "ghp_0123456789abcdefghij"));
        LabelsCheck check = new LabelsCheck(gateway, secrets);

        DoctorCheck.Result result = check.run();
        assertThat(result.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(result.message()).contains("ci:safe-to-merge");
    }

    @Test
    void labelsCheckPassesWhenAllLabelsPresent() {
        jchaos.fakes.RecordingGitHubGateway gateway = new jchaos.fakes.RecordingGitHubGateway();
        EnvSecrets secrets = new EnvSecrets(Map.of("GITHUB_API_KEY", "ghp_0123456789abcdefghij"));
        LabelsCheck check = new LabelsCheck(gateway, secrets);

        DoctorCheck.Result result = check.run();
        assertThat(result.status()).isEqualTo(DoctorCheck.Status.PASS);
        assertThat(result.message()).contains("all");
    }
}
