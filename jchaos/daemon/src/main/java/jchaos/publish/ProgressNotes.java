package jchaos.publish;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import jchaos.store.Candidate;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.StateReader;

/**
 * Turns the events of the audit trail into the lines of the progress comments on candidate issues and PRs
 * (architecture 4.4.1, step 5): a bullet per event that tells a person something, grouped by the issue or PR it belongs
 * on. Pure reading of SQLite, it never calls GitHub.
 *
 * <p>Every free-text value (an agent summary, a failure reason, a reason from a commit) is flattened to one line, cut
 * short and sanitized, because it is untrusted data.
 */
final class ProgressNotes {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm'Z'").withZone(ZoneOffset.UTC);
    private static final int EVENT_PAGE = 500;
    private static final int MAX_TEXT = 300;
    private static final int MAX_SUMMARY = 600;

    /** The kinds of job that work on a PR, so their lines belong on the PR as well as on the issue. */
    private static final Set<String> PR_JOB_KINDS = Set.of("review", "fix", "ci-assess");

    /** The comment of one issue or PR: its lines, and the id of the last event among them (the dedupe key). */
    record Posting(long lastEventId, List<String> lines) {}

    /** What one pass has to post, and the cursor to record once it has. */
    record Batch(long cursor, Map<Integer, Posting> postings) {}

    private record Note(String text, boolean issue, boolean pr) {}

    private final StateReader store;

    ProgressNotes(StateReader store) {
        this.store = store;
    }

    /**
     * Reads the events after {@code cursor} until the end of the trail or {@code maxNotes} lines. An event that needs a
     * candidate issue that does not exist yet ends the batch before that event.
     */
    Batch collect(long cursor, int maxNotes) {
        Map<Integer, List<String>> lines = new LinkedHashMap<>();
        Map<Integer, Long> lastIds = new HashMap<>();
        Map<String, Optional<Candidate>> candidates = new HashMap<>();
        int notes = 0;
        long consumed = cursor;
        while (notes < maxNotes) {
            List<Event> page = store.eventsAfter(consumed, EVENT_PAGE);
            for (Event event : page) {
                if (notes >= maxNotes) {
                    return batch(consumed, lines, lastIds);
                }
                Optional<Candidate> candidate = event.bugId()
                        .flatMap(bug -> candidates.computeIfAbsent(bug, store::candidate));
                Optional<Note> note = candidate.isPresent() ? note(event) : Optional.empty();
                if (note.isPresent()) {
                    Candidate c = candidate.get();
                    int issue = note.get().issue() ? c.issueNumber().orElse(0) : 0;
                    int pr = note.get().pr() ? prNumber(event, c) : 0;
                    if (note.get().issue() && issue == 0) {
                        return batch(consumed, lines, lastIds); // the issue is not published yet: wait for it
                    }
                    String line = "* `" + TIME.format(event.ts()) + "` " + note.get().text();
                    for (int target : new int[] {issue, pr}) {
                        if (target > 0) {
                            lines.computeIfAbsent(target, k -> new ArrayList<>()).add(line);
                            lastIds.put(target, event.id());
                            notes++;
                        }
                    }
                }
                consumed = event.id();
            }
            if (page.size() < EVENT_PAGE) {
                break;
            }
        }
        return batch(consumed, lines, lastIds);
    }

    private static Batch batch(long cursor, Map<Integer, List<String>> lines, Map<Integer, Long> lastIds) {
        Map<Integer, Posting> postings = new LinkedHashMap<>();
        lines.forEach((target, list) -> postings.put(target, new Posting(lastIds.get(target), List.copyOf(list))));
        return new Batch(cursor, postings);
    }

    private static int prNumber(Event event, Candidate candidate) {
        JsonNode detail = detail(event);
        int pr = detail.path("pr").asInt(detail.path("pr_number").asInt(0));
        return pr > 0 ? pr : candidate.prNumber().orElse(0);
    }

    // ---- the lines

    private Optional<Note> note(Event event) {
        JsonNode d = detail(event);
        return switch (event.type()) {
            case EventTypes.TRIAGE_VERDICT ->
                issue("Triage verdict: **" + text(d, "outcome") + "**" + (d.path("security").asBoolean() ? " (security)" : ""));
            case EventTypes.STATUS_CHANGED ->
                issue("Status: `" + text(d, "from") + "` → `" + text(d, "to") + "`" + because(d, "reason"));
            case EventTypes.PREREQUISITE_ADDED -> issue("Prerequisite added: `" + text(d, "prerequisite_bug_id") + "`");
            case EventTypes.PREREQUISITE_UNRESOLVED ->
                issue("Prerequisite could not be resolved: `" + text(d, "prerequisite_bug_id") + "`");
            case EventTypes.JOB_QUEUED ->
                job(event, d, kind -> "`" + kind + "` job queued" + attempt(d) + because(d, "reason"));
            case EventTypes.JOB_STARTED -> job(event, d, kind -> "`" + kind + "` job started" + attempt(d));
            case EventTypes.JOB_SUCCEEDED -> job(event, d, kind -> "`" + kind + "` job succeeded" + attempt(d));
            case EventTypes.JOB_FAILED ->
                job(event, d, kind -> "`" + kind + "` job failed" + attempt(d) + ": `" + text(d, "failure_reason") + "`"
                        + (d.path("will_retry").asBoolean() ? ", will retry" : ""));
            case EventTypes.JOB_LOST ->
                job(event, d, kind -> "`" + kind + "` job lost: `" + text(d, "failure_reason") + "`");
            case EventTypes.JOB_INTERRUPTED ->
                job(event, d, kind -> "`" + kind + "` job interrupted" + attempt(d) + because(d, "reason"));
            case EventTypes.JOB_CANCELLED ->
                job(event, d, kind -> "`" + kind + "` job cancelled" + attempt(d) + because(d, "reason"));
            case EventTypes.RESULT_ACCEPTED ->
                job(event, d, kind -> "`" + kind + "` result accepted: **" + text(d, "outcome") + "**" + summary(event));
            case EventTypes.RESULT_REJECTED ->
                job(event, d, kind -> "`" + kind + "` result rejected: " + list(d.path("errors"), "; "));
            case EventTypes.PR_OPENED ->
                issue("Opened PR #" + d.path("pr").asInt() + " from `" + text(d, "branch") + "`");
            case EventTypes.PR_MERGED ->
                both("Merged as `" + sha(text(d, "merge_commit")) + "`");
            case EventTypes.PR_CLOSED -> both("PR closed" + because(d, "reason"));
            case EventTypes.BRANCH_PUSHED -> pr("Pushed `" + sha(text(d, "head_sha")) + "` to `" + text(d, "branch") + "`");
            case EventTypes.BRANCH_UPDATED -> pr("Branch updated to `" + sha(text(d, "head_sha")) + "`" + because(d, "reason"));
            case EventTypes.CI_RUN_OBSERVED ->
                pr("CI run " + d.path("run_id").asText() + " for `" + sha(text(d, "head_sha")) + "`: "
                        + (text(d, "conclusion").isEmpty() ? text(d, "status") : text(d, "conclusion"))
                        + failedJobs(d.path("failed_jobs")));
            case EventTypes.CI_RETRIGGER ->
                pr("CI retriggered for `" + sha(text(d, "head_sha")) + "` (" + d.path("count").asInt() + ")" + because(d, "cause"));
            case EventTypes.CI_ASSESSED ->
                pr("CI assessment: **" + text(d, "outcome") + "**, confidence " + text(d, "confidence")
                        + failedJobs(d.path("failed_jobs")));
            case EventTypes.CI_WAIVER_REFUSED -> pr("CI waiver refused" + because(d, "condition"));
            case EventTypes.CI_ASSESS_UNAVAILABLE -> pr("CI assessment unavailable" + because(d, "failure_reason"));
            case EventTypes.GATE_EVALUATED -> pr("Merge gates for `" + sha(text(d, "head_sha")) + "`: " + gates(d));
            default -> Optional.empty();
        };
    }

    private static Optional<Note> issue(String text) {
        return Optional.of(new Note(text, true, false));
    }

    private static Optional<Note> pr(String text) {
        return Optional.of(new Note(text, false, true));
    }

    private static Optional<Note> both(String text) {
        return Optional.of(new Note(text, true, true));
    }

    /** A line about a job: on the issue, and on the PR too when the job kind works on a PR. */
    private Optional<Note> job(Event event, JsonNode d, java.util.function.Function<String, String> line) {
        String kind = d.hasNonNull("kind")
                ? text(d, "kind")
                : event.jobId().flatMap(store::job).map(j -> j.kind().wire()).orElse("");
        return Optional.of(new Note(line.apply(kind), true, PR_JOB_KINDS.contains(kind)));
    }

    /** The agent's summary of an accepted result, as an indented quote. */
    private String summary(Event event) {
        Optional<String> json = event.jobId().flatMap(store::job).flatMap(Job::resultJson);
        if (json.isEmpty()) {
            return "";
        }
        try {
            String summary = flat(JSON.readTree(json.get()).path("summary").asText(""), MAX_SUMMARY);
            return summary.isEmpty() ? "" : "\n  > " + summary;
        } catch (IOException e) {
            return "";
        }
    }

    private static String attempt(JsonNode d) {
        return d.hasNonNull("attempt") ? " (attempt " + d.path("attempt").asInt() + ")" : "";
    }

    private static String because(JsonNode d, String field) {
        String value = text(d, field);
        return value.isEmpty() ? "" : " (" + value + ")";
    }

    private static String failedJobs(JsonNode jobs) {
        String names = list(jobs, ", ");
        return names.isEmpty() ? "" : ", failed: " + names;
    }

    private static String list(JsonNode array, String separator) {
        List<String> items = new ArrayList<>();
        array.forEach(item -> items.add(flat(item.asText(), MAX_TEXT)));
        return items.stream().filter(s -> !s.isEmpty()).collect(Collectors.joining(separator));
    }

    private static String gates(JsonNode d) {
        return List.of("G1", "G2", "G3", "G4", "G5").stream()
                .map(g -> g + " " + text(d, g))
                .collect(Collectors.joining(", "));
    }

    private static String sha(String value) {
        return value.length() > 7 ? value.substring(0, 7) : value;
    }

    private static String text(JsonNode d, String field) {
        return flat(d.path(field).asText(""), MAX_TEXT);
    }

    /** Untrusted text on one line, cut to {@code max} characters, and neutralized for GitHub. */
    private static String flat(String value, int max) {
        String line = value.replaceAll("\\s+", " ").strip();
        if (line.length() > max) {
            line = line.substring(0, max).stripTrailing() + "…";
        }
        return TextSanitizer.sanitize(line);
    }

    private static JsonNode detail(Event event) {
        try {
            return JSON.readTree(event.detailJson().orElse("{}"));
        } catch (IOException e) {
            return JSON.createObjectNode();
        }
    }
}
