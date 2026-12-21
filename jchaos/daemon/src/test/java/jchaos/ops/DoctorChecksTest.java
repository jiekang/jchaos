package jchaos.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import jchaos.config.EnvSecrets;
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
    void credentialsCheckNamesVariablesButNeverValues() {
        String key = "ghp_0123456789abcdefghij";

        DoctorCheck.Result missing = new CredentialsCheck(new EnvSecrets(Map.of("GITHUB_API_KEY", key))).run();
        DoctorCheck.Result ok =
                new CredentialsCheck(new EnvSecrets(Map.of("GITHUB_API_KEY", key, "BOB_API_KEY", "bob-key-value-1234"))).run();

        assertThat(missing.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(missing.message()).contains("BOB_API_KEY").doesNotContain(key);
        assertThat(ok.status()).isEqualTo(DoctorCheck.Status.PASS);
        assertThat(ok.message()).doesNotContain(key).doesNotContain("bob-key-value-1234");
    }

    @Test
    void tokenScopesCheckFailsWhenApiKeyMissing() {
        TokenScopesCheck check = new TokenScopesCheck(null, new EnvSecrets(Map.of()));
        assertThat(check.run().status()).isEqualTo(DoctorCheck.Status.FAIL);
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
