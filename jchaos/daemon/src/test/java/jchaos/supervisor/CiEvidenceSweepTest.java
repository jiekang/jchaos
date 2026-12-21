package jchaos.supervisor;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import jchaos.config.JchaosConfig;
import jchaos.config.PrivateFiles;
import jchaos.fakes.MutableClock;
import jchaos.fakes.TestConfig;
import jchaos.fakes.WireMockGitHub;
import jchaos.store.SqliteStateStore;
import jchaos.watch.CiEvidenceStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CiEvidenceSweepTest {

    private static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");
    private static final String HEAD = "1".repeat(40);
    private static final String OLD_HEAD = "2".repeat(40);

    @TempDir
    Path home;

    private WireMockGitHub github;
    private SqliteStateStore store;
    private CiEvidenceStore evidence;
    private CiEvidenceSweep sweep;

    @BeforeEach
    void setUp() {
        github = new WireMockGitHub();
        MutableClock clock = new MutableClock(NOW);
        store = SqliteStateStore.open(home.resolve("state.db"), clock);
        JchaosConfig config = TestConfig.of(home, Map.of());
        evidence = new CiEvidenceStore(config);
        sweep = new CiEvidenceSweep(evidence, github.gateway(config, store, clock), config);
    }

    @AfterEach
    void tearDown() {
        github.close();
        store.close();
    }

    /** An evidence directory with a file, last changed {@code age} before {@code NOW}. */
    private Path directory(int pr, String head, long run, Duration age) throws IOException {
        Path directory = evidence.directory(pr, head, run);
        PrivateFiles.createDirectories(directory);
        Files.writeString(directory.resolve("ci-failure.log"), "log");
        Files.setLastModifiedTime(directory, FileTime.from(NOW.minus(age)));
        return directory;
    }

    @Test
    void keepsTheEvidenceOfTheOpenPrAtItsCurrentHead() throws IOException {
        github.pull(12, HEAD, true);
        Path current = directory(12, HEAD, 987, Duration.ofDays(1));

        assertThat(sweep.run(NOW)).isZero();

        assertThat(current).exists();
    }

    @Test
    void removesTheEvidenceOfASupersededHead() throws IOException {
        github.pull(12, HEAD, true);
        Path superseded = directory(12, OLD_HEAD, 900, Duration.ofHours(1));
        Path current = directory(12, HEAD, 987, Duration.ofHours(1));

        assertThat(sweep.run(NOW)).isEqualTo(1);

        assertThat(superseded).doesNotExist();
        assertThat(current).exists();
    }

    @Test
    void removesTheEvidenceOfAClosedPr() throws IOException {
        github.pull(13, HEAD, false);
        Path closed = directory(13, HEAD, 990, Duration.ofHours(1));

        assertThat(sweep.run(NOW)).isEqualTo(1);

        assertThat(closed).doesNotExist();
    }

    @Test
    void removesTheEvidenceOfAPrThatDoesNotExist() throws IOException {
        github.json(WireMockGitHub.REPO + "/pulls/14", 404, "{}");
        Path missing = directory(14, HEAD, 991, Duration.ofHours(1));

        assertThat(sweep.run(NOW)).isEqualTo(1);

        assertThat(missing).doesNotExist();
    }

    @Test
    void removesTheEvidenceOlderThanTheJobLogRetentionEvenForTheCurrentHead() throws IOException {
        github.pull(12, HEAD, true);
        Path expired = directory(12, HEAD, 987, Duration.ofDays(14));
        Path almost = directory(12, HEAD, 988, Duration.ofDays(14).minusMinutes(1));

        assertThat(sweep.run(NOW)).isEqualTo(1);

        assertThat(expired).doesNotExist();
        assertThat(almost).exists();
    }

    @Test
    void sweepsAllFourKindsInOneRunAndAsksGitHubOncePerPr() throws IOException {
        github.pull(12, HEAD, true);
        github.pull(13, HEAD, false);
        Path superseded = directory(12, OLD_HEAD, 900, Duration.ofHours(1));
        Path expired = directory(12, HEAD, 901, Duration.ofDays(30));
        Path current = directory(12, HEAD, 987, Duration.ofHours(1));
        Path closed = directory(13, HEAD, 990, Duration.ofHours(1));

        assertThat(sweep.run(NOW)).isEqualTo(3);

        assertThat(superseded).doesNotExist();
        assertThat(expired).doesNotExist();
        assertThat(closed).doesNotExist();
        assertThat(current).exists();
        assertThat(github.requests(WireMockGitHub.REPO + "/pulls/12")).isEqualTo(1);
    }

    @Test
    void leavesTheEvidenceOfAPrGitHubCannotBeAskedAbout() throws IOException {
        github.json(WireMockGitHub.REPO + "/pulls/12", 500, "");
        Path kept = directory(12, HEAD, 987, Duration.ofHours(1));

        assertThat(sweep.run(NOW)).isZero();

        assertThat(kept).exists();
    }

    @Test
    void removesASymbolicLinkAsALinkAndNeverTouchesItsTarget() throws IOException {
        github.pull(13, HEAD, false);
        Path target = Files.createDirectories(home.resolve("elsewhere"));
        Path precious = Files.writeString(target.resolve("precious.txt"), "keep me");
        Files.createDirectories(evidence.root());
        Path link = Files.createSymbolicLink(evidence.directory(13, HEAD, 990), target);

        assertThat(sweep.run(NOW)).isEqualTo(1);

        assertThat(Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
        assertThat(precious).hasContent("keep me");
    }

    @Test
    void doesNotFollowALinkInsideADirectory() throws IOException {
        github.pull(13, HEAD, false);
        Path target = Files.createDirectories(home.resolve("elsewhere"));
        Path precious = Files.writeString(target.resolve("precious.txt"), "keep me");
        Path closed = directory(13, HEAD, 990, Duration.ofHours(1));
        Files.createSymbolicLink(closed.resolve("inside"), target);

        assertThat(sweep.run(NOW)).isEqualTo(1);

        assertThat(closed).doesNotExist();
        assertThat(precious).hasContent("keep me");
    }

    @Test
    void ignoresWhatIsNotAnEvidenceDirectory() throws IOException {
        Path other = Files.createDirectories(evidence.root().resolve("notes"));

        assertThat(sweep.run(NOW)).isZero();

        assertThat(other).exists();
        assertThat(github.requests()).isZero();
    }

    @Test
    void doesNothingWithoutAnEvidenceArea() {
        assertThat(sweep.run(NOW)).isZero();
    }
}
