package jchaos.publish;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import jchaos.model.TriageVerdict;
import org.junit.jupiter.api.Test;

class TemplatesTest {

    private String readGolden(String filename) {
        String path = "/golden/templates/" + filename;
        try (InputStream in = getClass().getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalArgumentException("Resource not found: " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n").stripTrailing();
        } catch (IOException e) {
            throw new RuntimeException("Failed to read " + path, e);
        }
    }

    @Test
    void candidateIssueDiscoveredMatchesGolden() {
        String rendered = Templates.candidateIssueBody(
                "JDK-8212345",
                "Fix memory leak in HashMap",
                "0123456789abcdef0123456789abcdef01234567",
                false,
                Optional.empty(),
                Optional.empty());

        assertThat(rendered.replace("\r\n", "\n").stripTrailing())
                .isEqualTo(readGolden("candidate-issue-discovered.md"));
    }

    @Test
    void candidateIssueAcceptedMatchesGolden() {
        String rendered = Templates.candidateIssueBody(
                "JDK-8212345",
                "Fix memory leak in HashMap",
                "0123456789abcdef0123456789abcdef01234567",
                true,
                Optional.of(TriageVerdict.ACCEPT),
                Optional.of("Clean backport applies to JDK 11 with minor import adjustments."));

        assertThat(rendered.replace("\r\n", "\n").stripTrailing())
                .isEqualTo(readGolden("candidate-issue-accepted.md"));
    }

    @Test
    void candidateIssueExcludedMatchesGolden() {
        String rendered = Templates.candidateIssueBody(
                "JDK-8212346",
                "Feature not applicable to JDK 11",
                "1234567890abcdef1234567890abcdef12345678",
                false,
                Optional.of(TriageVerdict.EXCLUDE),
                Optional.of("Applies only to JDK 17+ foreign memory API."));

        assertThat(rendered.replace("\r\n", "\n").stripTrailing())
                .isEqualTo(readGolden("candidate-issue-excluded.md"));
    }

    @Test
    void dailyScanSummaryMatchesGolden() {
        Templates.DailyScanData data = new Templates.DailyScanData(
                LocalDate.of(2027, 1, 20),
                false,
                15,
                List.of(new Templates.DailyScanData.CandidateItem("JDK-8212345", "Fix memory leak in HashMap", true)),
                List.of(new Templates.DailyScanData.CandidateItem("JDK-8212346", "Feature not applicable to JDK 11", false)),
                List.of(new Templates.DailyScanData.CandidateItem("JDK-8212347", "Optimize string concatenation", false)),
                3,
                0,
                1,
                0,
                0,
                Optional.of("jdk-11.0.35-ga"),
                Optional.of(LocalDate.of(2027, 2, 16)));

        String rendered = Templates.dailyScanSummary(data);

        assertThat(rendered.replace("\r\n", "\n").stripTrailing())
                .isEqualTo(readGolden("daily-scan-summary.md"));
        assertThat(Templates.dailyScanTitle(LocalDate.of(2027, 1, 20), false))
                .isEqualTo("[jchaos] Daily scan 2027-01-20");
    }

    @Test
    void dailyScanSummaryStageMatchesGolden() {
        Templates.DailyScanData data = new Templates.DailyScanData(
                LocalDate.of(2027, 1, 20),
                true,
                15,
                List.of(new Templates.DailyScanData.CandidateItem("JDK-8212345", "Fix memory leak in HashMap", true)),
                List.of(new Templates.DailyScanData.CandidateItem("JDK-8212346", "Feature not applicable to JDK 11", false)),
                List.of(),
                3,
                0,
                1,
                1,
                0,
                Optional.of("jdk-11.0.35-ga"),
                Optional.of(LocalDate.of(2027, 2, 16)));

        String rendered = Templates.dailyScanSummary(data);

        assertThat(rendered.replace("\r\n", "\n").stripTrailing())
                .isEqualTo(readGolden("daily-scan-summary-stage.md"));
        assertThat(Templates.dailyScanTitle(LocalDate.of(2027, 1, 20), true))
                .isEqualTo("[stage] [jchaos] Daily scan 2027-01-20");
    }

    @Test
    void controlIssueMatchesGolden() {
        String rendered = Templates.controlIssueBody();

        assertThat(rendered.replace("\r\n", "\n").stripTrailing())
                .isEqualTo(readGolden("control-issue.md"));
        assertThat(Templates.controlIssueTitle()).isEqualTo("[jchaos] Control");
    }

    @Test
    void dailyReportMatchesGolden() {
        Templates.DailyReportData data = new Templates.DailyReportData(
                LocalDate.of(2027, 1, 20),
                false,
                1,
                0,
                3,
                2,
                1,
                0,
                8,
                6,
                1,
                0,
                0,
                0,
                0,
                0,
                0,
                2,
                1,
                0,
                1,
                1,
                125400L,
                12.50,
                45,
                1,
                2,
                4,
                Optional.empty(),
                Optional.empty(),
                0,
                0);

        String rendered = Templates.dailyReportBody(data);

        assertThat(rendered.replace("\r\n", "\n").stripTrailing())
                .isEqualTo(readGolden("daily-report.md"));
        assertThat(Templates.dailyReportTitle(LocalDate.of(2027, 1, 20), false))
                .isEqualTo("[jchaos] Daily report 2027-01-20");
    }

    @Test
    void dailyReportStageMatchesGolden() {
        Templates.DailyReportData data = new Templates.DailyReportData(
                LocalDate.of(2027, 1, 20),
                true,
                1,
                0,
                3,
                2,
                1,
                0,
                8,
                6,
                1,
                0,
                0,
                0,
                0,
                0,
                0,
                2,
                1,
                0,
                1,
                1,
                125400L,
                12.50,
                45,
                1,
                2,
                4,
                Optional.empty(),
                Optional.empty(),
                3,
                0);

        String rendered = Templates.dailyReportBody(data);

        assertThat(rendered.replace("\r\n", "\n").stripTrailing())
                .isEqualTo(readGolden("daily-report-stage.md"));
        assertThat(Templates.dailyReportTitle(LocalDate.of(2027, 1, 20), true))
                .isEqualTo("[stage] [jchaos] Daily report 2027-01-20");
    }

    @Test
    void alertIssueMatchesGolden() {
        String rendered = Templates.alertBody(
                "bob_unavailable_streak",
                "Bob API authentication or outage error occurred 3 consecutive times. Dispatcher paused.",
                Instant.parse("2027-01-20T02:00:00Z"));

        assertThat(rendered.replace("\r\n", "\n").stripTrailing())
                .isEqualTo(readGolden("alert-issue.md"));
        assertThat(Templates.alertIssueTitle()).isEqualTo("[jchaos] ALERT");
    }

    @Test
    void backportPrMatchesGolden() {
        String rendered = Templates.backportPrBody(
                "JDK-8212345",
                "Fix memory leak in HashMap",
                "0123456789abcdef0123456789abcdef01234567",
                "Applied patch cleanly with minor import adjustments.");

        assertThat(rendered.replace("\r\n", "\n").stripTrailing())
                .isEqualTo(readGolden("backport-pr.md"));
        assertThat(Templates.backportPrTitle("JDK-8212345", "Fix memory leak in HashMap"))
                .isEqualTo("Backport JDK-8212345: Fix memory leak in HashMap");
    }

    @Test
    void releaseReportMatchesGolden() {
        String rendered = Templates.releaseReportBody(
                "jdk-11.0.34-ga",
                "0123456789abcdef0123456789abcdef01234567",
                Optional.of("jdk-11.0.33-ga"),
                List.of("JDK-8212345: Fix memory leak in HashMap", "JDK-8212348: Security fix for TLS session resumption"),
                "make images and java -version verified cleanly. All GitHub Actions sanity checks passed.");

        assertThat(rendered.replace("\r\n", "\n").stripTrailing())
                .isEqualTo(readGolden("release-report.md"));
    }

    @Test
    void releaseFailureMatchesGolden() {
        String rendered = Templates.releaseFailureBody(
                "jdk-11.0.34-ga",
                "0123456789abcdef0123456789abcdef01234567",
                "VERSION_MISMATCH",
                "Release build version mismatch: expected 11.0.34, found 11.0.33.");

        assertThat(rendered.replace("\r\n", "\n").stripTrailing())
                .isEqualTo(readGolden("release-failure.md"));
    }
}
