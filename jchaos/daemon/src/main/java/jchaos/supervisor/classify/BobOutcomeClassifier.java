package jchaos.supervisor.classify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import jchaos.model.JobKind;

/**
 * Failure classification of a finished job container: the table of architecture 7.5.1 and the order of 7.5.2 step 4 as a
 * pure function of {@link Facts}.
 *
 * <ol>
 *   <li>The supervisor killed the container at the timeout: {@code TIMEOUT}.</li>
 *   <li>{@code release}: exit 0 passes, anything else fails ({@code OOM_KILLED} first), no {@code result.json}.</li>
 *   <li>Exit 0 and a valid {@code result.json}: success.</li>
 *   <li>{@code OOMKilled} or exit 137: {@code OOM_KILLED}.</li>
 *   <li>Otherwise the last events of {@code bob.jsonl} and the container's stderr decide: a Bob authentication, API or
 *       network error is {@code BOB_UNAVAILABLE} (no attempt consumed), a turn or cost limit is
 *       {@code LIMIT_REACHED}, else a non-zero exit is {@code NON_ZERO_EXIT_<code>} and exit 0 without a valid result
 *       is {@code INVALID_RESULT}.</li>
 * </ol>
 *
 * <p>The signatures follow the source of Bob Shell 2.1.0 (architecture 7.2.2), which has not been run: a limit is an
 * {@code error} event {@code {severity, message}} (no {@code code}) followed by a {@code result}, matched by the words
 * of its message ({@code code} is read too if a Bob version has one); an authentication or outage failure is not an
 * event but a line {@code Error: <title>. <description>} on stderr, which the entrypoint copies to the container's
 * stderr. The fixtures in {@code src/test/resources/bob-fixtures} are replaced by real captures in phase 8. Only the
 * last event that is not a {@code result} counts, and only if it is an error: an error that Bob recovered from,
 * followed by more work, says nothing.
 *
 * <p><b>Trust.</b> {@code bob.jsonl} is written through the agent's container, so a hostile agent can forge a final
 * event that names an authentication failure. Every {@code BOB_UNAVAILABLE} pauses the dispatcher for {@code bob.outage-pause} and
 * increments {@code bob_unavailable_streak}.
 */
public final class BobOutcomeClassifier {

    /** Only the tail of the stream is looked at. */
    static final int MAX_EVENTS = 20;

    private static final ObjectMapper JSON = new ObjectMapper();

    /** The messages of Bob Shell 2.1.0 are "The task reached the maximum of N turns." and "...the cost limit of X...". */
    private static final Pattern LIMIT = Pattern.compile(
            "max[_ -]?turns?|max[_ -]?cost|turn[s]? limit|cost limit|maximum (?:of )?(?:\\d+ )?turns?"
                    + "|budget (?:exceeded|reached)|limit (?:was )?reached");
    private static final Pattern UNAVAILABLE = Pattern.compile(
            "authenticat|auth[_ -]?error|unauthori[sz]ed|forbidden|api[_ -]?key|\\b40[13]\\b|\\b429\\b|\\b50[234]\\b"
                    + "|unavailable|overloaded|rate[_ -]?limit|econn|enotfound|etimedout|eai_again|network (?:error|unreachable)"
                    + "|socket hang up|connection (?:refused|reset|error|timed out)");
    /** For the container's own stderr, which has no structure: only plain transport failures. */
    private static final Pattern TRANSPORT = Pattern.compile("econnrefused|econnreset|enotfound|etimedout|eai_again|socket hang up");
    /**
     * The lines that Bob Shell 2.1.0 prints for a failure it cannot continue after: {@code Error: <title>. <description>},
     * only at the start of a line (an optional colour code first), so a build log that merely mentions them does not count.
     */
    private static final Pattern BOB_ERROR_LINE = Pattern.compile(
            "^(?:\\x1b\\[[0-9;]*m)*\\s*error:\\s*(?:request failed\\.\\s*(?:invalid or expired api key|authentication failed)"
                    + "|connection failed|server error|rate limit exceeded|bob api key is required)",
            Pattern.MULTILINE);

    private BobOutcomeClassifier() {}

    public static Classification classify(Facts facts) {
        if (facts.timedOut()) {
            return Classification.failed(Classification.TIMEOUT);
        }
        int exit = facts.exitCode().orElseThrow();
        if (facts.kind() == JobKind.RELEASE) {
            if (facts.oomKilled() || exit == 137) {
                return Classification.failed(Classification.OOM_KILLED);
            }
            return exit == 0 ? Classification.succeeded() : Classification.failed(Classification.NON_ZERO_EXIT + exit);
        }
        if (exit == 0 && facts.result() == ResultState.VALID) {
            return Classification.succeeded();
        }
        if (facts.oomKilled() || exit == 137) {
            return Classification.failed(Classification.OOM_KILLED);
        }
        switch (lastError(facts)) {
            case UNAVAILABLE -> {
                return Classification.bobUnavailable();
            }
            case LIMIT -> {
                return Classification.failed(Classification.LIMIT_REACHED);
            }
            default -> {
                return Classification.failed(exit == 0 ? Classification.INVALID_RESULT : Classification.NON_ZERO_EXIT + exit);
            }
        }
    }

    private enum ErrorKind {
        NONE,
        LIMIT,
        UNAVAILABLE
    }

    private static ErrorKind lastError(Facts facts) {
        List<String> events = facts.lastEvents();
        List<String> tail = events.subList(Math.max(0, events.size() - MAX_EVENTS), events.size());
        for (int i = tail.size() - 1; i >= 0; i--) {
            Optional<JsonNode> event = parse(tail.get(i));
            if (event.isEmpty()) {
                continue; // a truncated or foreign line
            }
            String type = text(event.get(), "type");
            if (type.equals("result")) {
                continue;
            }
            if (type.equals("error")) {
                return kindOf(event.get());
            }
            return fromStderr(facts); // the stream's last word is not an error
        }
        return fromStderr(facts);
    }

    private static ErrorKind kindOf(JsonNode error) {
        String code = text(error, "code").toLowerCase(Locale.ROOT);
        String message = text(error, "message").toLowerCase(Locale.ROOT);
        String both = code + " " + message;
        if (LIMIT.matcher(both).find()) {
            return ErrorKind.LIMIT;
        }
        if (UNAVAILABLE.matcher(both).find()) {
            return ErrorKind.UNAVAILABLE;
        }
        return ErrorKind.NONE;
    }

    private static ErrorKind fromStderr(Facts facts) {
        String stderr = facts.containerStderrTail().toLowerCase(Locale.ROOT);
        return TRANSPORT.matcher(stderr).find() || BOB_ERROR_LINE.matcher(stderr).find()
                ? ErrorKind.UNAVAILABLE
                : ErrorKind.NONE;
    }

    private static Optional<JsonNode> parse(String line) {
        try {
            JsonNode node = JSON.readTree(line);
            return node != null && node.isObject() ? Optional.of(node) : Optional.empty();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return Optional.empty();
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : "";
    }
}
