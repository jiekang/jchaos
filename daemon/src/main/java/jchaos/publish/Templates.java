package jchaos.publish;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import jchaos.github.Markers;
import jchaos.model.CandidateStatus;
import jchaos.model.TriageVerdict;
import jchaos.store.Candidate;

/**
 * Text templates for GitHub issues, PRs, comments, and daily reports (architecture 4.2, 4.3, 5.4, 6, 8.2, 12, 14).
 *
 * <p>All dynamic text originating from untrusted upstream commits or agent notes is sanitized via {@link TextSanitizer}
 * before insertion.
 */
public final class Templates {

    private Templates() {}

    // ---- Candidate Issue (Architecture 4.2)

    public static String candidateIssueTitle(String bugId, String summary) {
        return "[backport] " + bugId + ": " + TextSanitizer.sanitize(summary);
    }

    public static String candidateIssueBody(Candidate candidate) {
        return candidateIssueBody(
                candidate.bugId(),
                candidate.title(),
                candidate.upstreamCommit(),
                candidate.security(),
                candidate.triageVerdict(),
                candidate.triageReason());
    }

    public static String candidateIssueBody(
            String bugId,
            String title,
            String upstreamCommit,
            boolean security,
            Optional<TriageVerdict> triageVerdict,
            Optional<String> triageReason) {
        StringBuilder sb = new StringBuilder();
        sb.append("## Backport of ").append(bugId).append(": ").append(TextSanitizer.sanitize(title)).append("\n\n");
        sb.append("* **Upstream commit:** https://github.com/openjdk/jdk/commit/").append(upstreamCommit).append("\n");
        sb.append("* **JBS bug:** https://bugs.openjdk.org/browse/").append(bugId).append("\n");

        if (triageVerdict.isPresent()) {
            sb.append("* **Verdict:** ").append(triageVerdict.get().name()).append("\n");
        } else {
            sb.append("* **Verdict:** PENDING\n");
        }

        sb.append("* **Security:** ").append(security ? "Yes (cpu-security)" : "No").append("\n\n");

        sb.append("### Triage Rationale\n");
        if (triageReason.isPresent() && !triageReason.get().isBlank()) {
            sb.append(TextSanitizer.sanitize(triageReason.get())).append("\n\n");
        } else {
            sb.append("Pending triage.\n\n");
        }

        sb.append(Markers.render(new Markers.BackportMarker(bugId, upstreamCommit)));
        return sb.toString();
    }

    // ---- Daily Scan Summary (Architecture 6)

    public static String dailyScanTitle(LocalDate date, boolean stageMode) {
        return (stageMode ? "[stage] " : "") + "[jchaos] Daily scan " + date;
    }

    public record DailyScanData(
            LocalDate date,
            boolean stageMode,
            int commitsScanned,
            List<CandidateItem> accepted,
            List<CandidateItem> excluded,
            List<CandidateItem> triagePending,
            int skippedNoJbsId,
            int duplicateBugCommits,
            int securityCount,
            int stagedCount,
            int stageBlockedCount,
            Optional<String> nextReleaseTag,
            Optional<LocalDate> nextReleaseDate) {

        public record CandidateItem(String bugId, String title, boolean security) {}
    }

    public static String dailyScanSummary(DailyScanData data) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Daily Scan: ").append(data.date()).append("\n\n");
        sb.append("## Summary\n");
        sb.append("* **Commits scanned:** ").append(data.commitsScanned()).append("\n");
        sb.append("* **Accepted:** ").append(data.accepted().size()).append("\n");
        sb.append("* **Excluded:** ").append(data.excluded().size()).append("\n");
        sb.append("* **Triage pending:** ").append(data.triagePending().size()).append("\n");
        sb.append("* **Skipped (no JBS ID):** ").append(data.skippedNoJbsId()).append("\n");
        sb.append("* **Duplicate bug commits:** ").append(data.duplicateBugCommits()).append("\n");
        sb.append("* **Security items:** ").append(data.securityCount()).append("\n");

        if (data.stageMode()) {
            sb.append("* **Staged candidates:** ").append(data.stagedCount()).append("\n");
            sb.append("* **Stage blocked operations:** ").append(data.stageBlockedCount()).append("\n");
        }

        sb.append("\n## Candidates\n");

        sb.append("### Accepted\n");
        if (data.accepted().isEmpty()) {
            sb.append("None.\n\n");
        } else {
            for (DailyScanData.CandidateItem item : data.accepted()) {
                sb.append("* [").append(item.bugId()).append("](https://bugs.openjdk.org/browse/").append(item.bugId()).append("): ")
                        .append(TextSanitizer.sanitize(item.title()));
                if (item.security()) {
                    sb.append(" [Security]");
                }
                sb.append("\n");
            }
            sb.append("\n");
        }

        sb.append("### Excluded\n");
        if (data.excluded().isEmpty()) {
            sb.append("None.\n\n");
        } else {
            for (DailyScanData.CandidateItem item : data.excluded()) {
                sb.append("* [").append(item.bugId()).append("](https://bugs.openjdk.org/browse/").append(item.bugId()).append("): ")
                        .append(TextSanitizer.sanitize(item.title())).append("\n");
            }
            sb.append("\n");
        }

        if (!data.triagePending().isEmpty()) {
            sb.append("### Triage Pending\n");
            for (DailyScanData.CandidateItem item : data.triagePending()) {
                sb.append("* [").append(item.bugId()).append("](https://bugs.openjdk.org/browse/").append(item.bugId()).append("): ")
                        .append(TextSanitizer.sanitize(item.title())).append("\n");
            }
            sb.append("\n");
        }

        sb.append("## Next Scheduled Release\n");
        if (data.nextReleaseTag().isPresent() && data.nextReleaseDate().isPresent()) {
            sb.append("* **Tag:** `").append(data.nextReleaseTag().get()).append("`\n");
            sb.append("* **Date:** ").append(data.nextReleaseDate().get()).append("\n");
        } else {
            sb.append("No upcoming release scheduled.\n");
        }

        return sb.toString().stripTrailing();
    }

    // ---- Control Issue (Architecture 4.3, 3.5)

    public static String controlIssueTitle() {
        return "[jchaos] Control";
    }

    public static String controlIssueBody() {
        return """
                # jchaos Control Issue

                This issue serves as the repository-level kill switch for the `jchaos` daemon.

                ## Usage
                * Add the label **`jchaos-paused`** to pause all job dispatching immediately. Running containers will complete, but no new jobs will be started.
                * Remove the label **`jchaos-paused`** to resume normal job dispatching.

                This control is honored in both **production** and **stage** modes.
                """.stripTrailing();
    }

    // ---- Daily Report (Architecture 12)

    public static String dailyReportTitle(LocalDate date, boolean stageMode) {
        return (stageMode ? "[stage] " : "") + "[jchaos] Daily report " + date;
    }

    public record DailyReportData(
            LocalDate date,
            boolean stageMode,
            int scansCompleted,
            int scansStarted,
            int triageAccepted,
            int triageExcluded,
            int triageSecurity,
            int duplicateBugCommits,
            int jobsStarted,
            int jobsSucceeded,
            int jobsFailed,
            int jobsLost,
            int jobsInterrupted,
            int jobsCancelled,
            int containerCrashes,
            int oomKills,
            int limitReached,
            int prsOpened,
            int prsMerged,
            int prsClosed,
            int ciRetriggers,
            int ciUnrelated,
            double costUsed,
            int queuedJobs,
            int runningJobs,
            int inFlightCandidates,
            Optional<String> releaseActivity,
            Optional<String> versionBumpStatus,
            int stagedCandidates,
            int stageBlockedOperations,
            CiAssessmentReport ciAssessment) {

        /** A report without CI assessment activity. */
        public DailyReportData(
                LocalDate date,
                boolean stageMode,
                int scansCompleted,
                int scansStarted,
                int triageAccepted,
                int triageExcluded,
                int triageSecurity,
                int duplicateBugCommits,
                int jobsStarted,
                int jobsSucceeded,
                int jobsFailed,
                int jobsLost,
                int jobsInterrupted,
                int jobsCancelled,
                int containerCrashes,
                int oomKills,
                int limitReached,
                int prsOpened,
                int prsMerged,
                int prsClosed,
                int ciRetriggers,
                int ciUnrelated,
                double costUsed,
                int queuedJobs,
                int runningJobs,
                int inFlightCandidates,
                Optional<String> releaseActivity,
                Optional<String> versionBumpStatus,
                int stagedCandidates,
                int stageBlockedOperations) {
            this(
                    date,
                    stageMode,
                    scansCompleted,
                    scansStarted,
                    triageAccepted,
                    triageExcluded,
                    triageSecurity,
                    duplicateBugCommits,
                    jobsStarted,
                    jobsSucceeded,
                    jobsFailed,
                    jobsLost,
                    jobsInterrupted,
                    jobsCancelled,
                    containerCrashes,
                    oomKills,
                    limitReached,
                    prsOpened,
                    prsMerged,
                    prsClosed,
                    ciRetriggers,
                    ciUnrelated,
                    costUsed,
                    queuedJobs,
                    runningJobs,
                    inFlightCandidates,
                    releaseActivity,
                    versionBumpStatus,
                    stagedCandidates,
                    stageBlockedOperations,
                    CiAssessmentReport.NONE);
        }
    }

    /**
     * The CI assessment part of the daily report (architecture 12).
     *
     * @param assessed       {@code ci_assessed} events of the day by outcome, then confidence (a key such as
     *                       {@code UNRELATED, HIGH}), in key order
     * @param waiversGranted {@code ci_waiver_granted} events of the day
     * @param mergedWaivers  for each PR merged that day that carried a waiver, the waived job names
     * @param refusals       {@code ci_waiver_refused} events of the day, with the failing condition
     * @param unavailable    {@code ci_assess_unavailable} events of the day
     */
    public record CiAssessmentReport(
            java.util.SortedMap<String, Integer> assessed,
            int waiversGranted,
            List<MergedWaiver> mergedWaivers,
            List<WaiverRefusal> refusals,
            int unavailable) {

        public static final CiAssessmentReport NONE =
                new CiAssessmentReport(new java.util.TreeMap<>(), 0, List.of(), List.of(), 0);
    }

    /** A PR merged with a CI waiver, and the failed jobs the waiver covered. */
    public record MergedWaiver(int prNumber, List<String> jobs) {}

    /** A refused CI waiver and the condition ({@code W1} to {@code W6}) that failed. */
    public record WaiverRefusal(int prNumber, String condition) {}

    public static String dailyReportBody(DailyReportData data) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Daily Report: ").append(data.date()).append("\n\n");

        sb.append("## Scans & Triage\n");
        sb.append("* **Scans completed:** ").append(data.scansCompleted())
                .append(" (").append(data.scansStarted()).append(" started / in-flight)\n");
        sb.append("* **Commits triaged:** ").append(data.triageAccepted() + data.triageExcluded()).append("\n");
        sb.append("  * **Accepted:** ").append(data.triageAccepted())
                .append(" (").append(data.triageSecurity()).append(" security)\n");
        sb.append("  * **Excluded:** ").append(data.triageExcluded()).append("\n");
        sb.append("* **Duplicate bug commits:** ").append(data.duplicateBugCommits()).append("\n\n");

        sb.append("## Jobs Execution\n");
        sb.append("* **Jobs started:** ").append(data.jobsStarted()).append("\n");
        sb.append("* **Jobs succeeded:** ").append(data.jobsSucceeded()).append("\n");
        sb.append("* **Jobs failed:** ").append(data.jobsFailed()).append("\n");
        sb.append("* **Jobs lost / interrupted / cancelled:** ")
                .append(data.jobsLost()).append(" / ")
                .append(data.jobsInterrupted()).append(" / ")
                .append(data.jobsCancelled()).append("\n");
        sb.append("* **Container crashes:** ").append(data.containerCrashes())
                .append(" (OOM kills: ").append(data.oomKills())
                .append(", Limit reached: ").append(data.limitReached()).append(")\n\n");

        sb.append("## Pull Requests & CI\n");
        sb.append("* **PRs opened:** ").append(data.prsOpened()).append("\n");
        sb.append("* **PRs merged:** ").append(data.prsMerged()).append("\n");
        sb.append("* **PRs closed:** ").append(data.prsClosed()).append("\n");
        sb.append("* **CI retriggers:** ").append(data.ciRetriggers())
                .append(" (CI_UNRELATED: ").append(data.ciUnrelated()).append(")\n\n");

        appendCiAssessment(sb, data.ciAssessment());

        sb.append("## Bob Resource Usage\n");
        sb.append(String.format(java.util.Locale.ROOT, "* **Cost used:** %.2f Bobcoins\n\n", data.costUsed()));

        sb.append("## Queue & In-Flight Status\n");
        sb.append("* **Queue depth:** ").append(data.queuedJobs()).append(" queued, ")
                .append(data.runningJobs()).append(" running\n");
        sb.append("* **In-flight candidates:** ").append(data.inFlightCandidates()).append("\n\n");

        sb.append("## Releases\n");
        sb.append("* **Release activity:** ").append(data.releaseActivity().orElse("None")).append("\n");
        sb.append("* **Version-bump PR:** ").append(data.versionBumpStatus().orElse("None")).append("\n");

        if (data.stageMode()) {
            sb.append("\n## Stage Mode\n");
            sb.append("* **Staged candidates:** ").append(data.stagedCandidates()).append("\n");
            sb.append("* **Stage blocked operations:** ").append(data.stageBlockedOperations()).append("\n");
        }

        return sb.toString().stripTrailing();
    }

    private static void appendCiAssessment(StringBuilder sb, CiAssessmentReport report) {
        sb.append("## CI Assessment\n");
        int assessed = report.assessed().values().stream().mapToInt(Integer::intValue).sum();
        sb.append("* **Assessments:** ").append(assessed).append("\n");
        report.assessed().forEach((key, count) ->
                sb.append("  * ").append(TextSanitizer.sanitize(key)).append(": ").append(count).append("\n"));
        sb.append("* **Waivers granted:** ").append(report.waiversGranted()).append("\n");
        for (MergedWaiver merged : report.mergedWaivers()) {
            sb.append("  * PR #").append(merged.prNumber()).append(" merged with a waiver for ")
                    .append(merged.jobs().stream()
                            .map(job -> "`" + TextSanitizer.sanitize(job) + "`")
                            .collect(java.util.stream.Collectors.joining(", ")))
                    .append("\n");
        }
        sb.append("* **Waivers refused:** ").append(report.refusals().size()).append("\n");
        for (WaiverRefusal refusal : report.refusals()) {
            sb.append("  * PR #").append(refusal.prNumber()).append(": ")
                    .append(TextSanitizer.sanitize(refusal.condition())).append("\n");
        }
        sb.append("* **Assessments unavailable:** ").append(report.unavailable()).append("\n\n");
    }

    // ---- Alert Issue / Comment (Architecture 12)

    public static String alertIssueTitle() {
        return "[jchaos] ALERT";
    }

    public static String alertBody(String rule, String details, Instant timestamp) {
        StringBuilder sb = new StringBuilder();
        sb.append("## :warning: jchaos Alert: `").append(rule).append("`\n\n");
        sb.append("* **Rule:** `").append(rule).append("`\n");
        sb.append("* **Timestamp:** ").append(timestamp).append("\n\n");
        sb.append("### Details\n");
        sb.append(TextSanitizer.sanitize(details).stripTrailing());
        return sb.toString();
    }

    // ---- Backport PR (Architecture 8.2)

    public static String backportPrTitle(String bugId, String summary) {
        return "Backport " + bugId + ": " + TextSanitizer.sanitize(summary);
    }

    public static String backportPrBody(String bugId, String title, String upstreamCommit, String adaptationNotes) {
        StringBuilder sb = new StringBuilder();
        sb.append("## Backport of ").append(bugId).append(": ").append(TextSanitizer.sanitize(title)).append("\n\n");
        sb.append("* **Upstream commit:** https://github.com/openjdk/jdk/commit/").append(upstreamCommit).append("\n");
        sb.append("* **JBS bug:** https://bugs.openjdk.org/browse/").append(bugId).append("\n\n");

        sb.append("### Adaptation Notes\n");
        if (adaptationNotes != null && !adaptationNotes.isBlank()) {
            sb.append(TextSanitizer.sanitize(adaptationNotes)).append("\n\n");
        } else {
            sb.append("None.\n\n");
        }

        sb.append(Markers.render(new Markers.BackportMarker(bugId, upstreamCommit)));
        return sb.toString();
    }

    public static String prBody(Candidate candidate, jchaos.result.JobResult result, Markers.BackportMarker marker) {
        String adaptations = String.join("\n", result.adaptations());
        String body = backportPrBody(candidate.bugId(), candidate.title(), candidate.upstreamCommit(), adaptations);
        if (candidate.issueNumber().isPresent()) {
            // Standard GitHub closing keyword: links the PR to the candidate issue
            return "Closes #" + candidate.issueNumber().getAsInt() + "\n\n" + body;
        }
        return body;
    }

    public static String reviewBody(jchaos.result.JobResult result) {
        StringBuilder sb = new StringBuilder();
        sb.append("## Automated Review Verdict: ").append(result.outcome().name()).append("\n\n");
        sb.append(TextSanitizer.sanitize(result.summary())).append("\n\n");
        if (!result.findings().isEmpty()) {
            sb.append("### Findings\n");
            for (jchaos.result.JobResult.Finding f : result.findings()) {
                sb.append("* **[").append(f.severity().toUpperCase()).append("]** `")
                        .append(TextSanitizer.sanitize(f.file())).append("`: ")
                        .append(TextSanitizer.sanitize(f.note())).append("\n");
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    // ---- Progress comments (Architecture 4.4.1)

    /** A timeline comment of the lines {@link ProgressNotes} wrote for one issue or PR. */
    public static String progressComment(java.util.List<String> lines) {
        return "### jchaos progress\n\n" + String.join("\n", lines);
    }

    // ---- CI Assessment & Waiver (Architecture 8.3.1)

    public static String ciWaiverBody(jchaos.result.JobResult result) {
        StringBuilder sb = new StringBuilder();
        sb.append("## Automated CI Waiver Granted\n\n");
        sb.append(TextSanitizer.sanitize(result.summary())).append("\n\n");
        if (!result.failures().isEmpty()) {
            sb.append("### Waived Jobs\n");
            for (jchaos.result.JobResult.Failure f : result.failures()) {
                sb.append("* `").append(TextSanitizer.sanitize(f.job())).append("` (")
                        .append(f.category().wire()).append("): ")
                        .append(TextSanitizer.sanitize(f.note())).append("\n");
            }
            sb.append("\n");
        }
        return sb.toString().stripTrailing();
    }

    public static String ciAssessmentBody(jchaos.result.JobResult result) {
        StringBuilder sb = new StringBuilder();
        sb.append("## Automated CI Assessment: ").append(result.outcome().name());
        result.confidence().ifPresent(c -> sb.append(" (").append(c.name()).append(" confidence)"));
        sb.append("\n\n");
        sb.append(TextSanitizer.sanitize(result.summary())).append("\n\n");
        if (!result.failures().isEmpty()) {
            sb.append("### Assessed Jobs\n");
            for (jchaos.result.JobResult.Failure f : result.failures()) {
                sb.append("* `").append(TextSanitizer.sanitize(f.job())).append("`: ")
                        .append(f.verdict().wire()).append(", ")
                        .append(f.category().wire()).append("\n")
                        .append("  * Note: ").append(TextSanitizer.sanitize(f.note())).append("\n")
                        .append("  * Evidence: ").append(TextSanitizer.sanitize(f.evidence())).append("\n");
            }
            sb.append("\n");
        }
        return sb.toString().stripTrailing();
    }

    // ---- Release Issues (Architecture 5.4)

    public static String releaseReportTitle(String tag) {
        return "[jchaos] Release " + tag;
    }

    public static String releaseReportBody(
            String tag,
            String baseSha,
            Optional<String> previousTag,
            List<String> backports,
            String verificationSummary) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Release ").append(tag).append("\n\n");
        sb.append("* **Base commit:** `").append(baseSha).append("`\n");
        if (previousTag.isPresent()) {
            sb.append("* **Previous release:** `").append(previousTag.get()).append("`\n");
        }
        sb.append("\n## Verification Summary\n");
        sb.append(verificationSummary).append("\n\n");

        sb.append("## Included Backports (").append(backports.size()).append(")\n");
        if (backports.isEmpty()) {
            sb.append("None.\n\n");
        } else {
            for (String bp : backports) {
                sb.append("* ").append(TextSanitizer.sanitize(bp)).append("\n");
            }
            sb.append("\n");
        }

        sb.append(Markers.render(new Markers.ReleaseMarker(tag, Markers.Role.REPORT)));
        return sb.toString();
    }

    public static String releaseFailureTitle(String tag) {
        return "[jchaos] Release Failure " + tag;
    }

    public static String releaseFailureBody(
            String tag,
            String baseSha,
            String failureReason,
            String details) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Release Verification Failure: ").append(tag).append("\n\n");
        sb.append("* **Base commit:** `").append(baseSha).append("`\n");
        sb.append("* **Failure reason:** `").append(failureReason).append("`\n\n");
        sb.append("### Failure Details\n");
        sb.append(TextSanitizer.sanitize(details)).append("\n\n");
        sb.append(Markers.render(new Markers.ReleaseMarker(tag, Markers.Role.FAILURE)));
        return sb.toString();
    }
}
