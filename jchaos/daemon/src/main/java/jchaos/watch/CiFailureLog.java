package jchaos.watch;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The format of {@code ci-failure.log} (architecture 8.3.1): a one-line preface, then one section per failed job,
 * headed by the job name.
 *
 * <pre>
 * CI run 987 of PR #12 at &lt;head sha&gt; concluded failure.
 *
 * === test-linux-x64 (failure, 1234 bytes) ===
 * &lt;exactly 1234 bytes of log, the last 200 KiB of the job log at most&gt;
 * </pre>
 *
 * <p>The header names the byte length of the section, and {@link #section} reads a section by that length. A job
 * log is untrusted and may contain a line that looks like a header, but such a line is inside the counted bytes and
 * never read as one. Waiver condition W3 looks quotations up with {@link #section}.
 */
public final class CiFailureLog {

    /** The most bytes of one job log that go into the file. */
    public static final int MAX_JOB_BYTES = 200 * 1024;

    private static final Pattern HEADER = Pattern.compile("=== (.+) \\(([A-Za-z_]+), (\\d+) bytes\\) ===");

    private CiFailureLog() {}

    /** One failed job: its name, its GitHub conclusion and the end of its log. */
    public record Section(String job, String conclusion, String text) {}

    /**
     * Renders the file.
     *
     * @param omitted names of failed jobs left out because there were more than the assessment covers
     */
    public static String render(
            int prNumber, String headSha, long runId, String runConclusion, List<Section> sections, List<String> omitted) {
        StringBuilder out = new StringBuilder();
        out.append("CI run ").append(runId).append(" of PR #").append(prNumber).append(" at ").append(headSha)
                .append(" concluded ").append(runConclusion).append(".\n");
        if (!omitted.isEmpty()) {
            out.append("Failed jobs not included (more failed than an assessment covers): ")
                    .append(String.join(", ", omitted.stream().map(CiFailureLog::oneLine).toList())).append('\n');
        }
        for (Section section : sections) {
            byte[] text = section.text().getBytes(StandardCharsets.UTF_8);
            out.append("\n=== ").append(oneLine(section.job())).append(" (")
                    .append(section.conclusion().replaceAll("[^A-Za-z_]", "_")).append(", ").append(text.length)
                    .append(" bytes) ===\n").append(section.text()).append('\n');
        }
        return out.toString();
    }

    /**
     * The log text of the section of {@code job}, or empty if the file has no such section. Headers inside a
     * section's counted bytes are not seen.
     */
    public static Optional<String> section(String log, String job) {
        byte[] bytes = log.getBytes(StandardCharsets.UTF_8);
        int position = 0;
        while (position < bytes.length) {
            int end = lineEnd(bytes, position);
            Matcher header = HEADER.matcher(new String(bytes, position, end - position, StandardCharsets.UTF_8));
            int next = Math.min(end + 1, bytes.length);
            if (header.matches()) {
                long length = Long.parseLong(header.group(3));
                if (length > bytes.length - next) {
                    return Optional.empty(); // a damaged file: the section is longer than the rest
                }
                if (header.group(1).equals(oneLine(job))) {
                    return Optional.of(new String(bytes, next, (int) length, StandardCharsets.UTF_8));
                }
                next += (int) length + 1; // the text and the newline after it
            }
            position = next;
        }
        return Optional.empty();
    }

    private static int lineEnd(byte[] bytes, int from) {
        int i = from;
        while (i < bytes.length && bytes[i] != '\n') {
            i++;
        }
        return i;
    }

    private static String oneLine(String name) {
        return name.replaceAll("[\\r\\n]+", " ");
    }
}
