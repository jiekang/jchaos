package jchaos.ops;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * An operator command file, schema {@code jchaos.command.v1} (architecture 14.4). {@link #parse} is the validation:
 * the schema of the document written out as code, because the document is the contract and no schema file is shipped.
 *
 * @param id      the ULID that makes applying idempotent
 * @param ts      when {@code jchaosctl} wrote the command
 * @param command the command
 * @param args    the arguments: {@code bug_id} of {@code cancel}, {@code tag} and {@code branch} of {@code release-verify}
 */
public record OperatorCommand(String id, Instant ts, Name command, Map<String, String> args) {

    public static final String SCHEMA = "jchaos.command.v1";

    /** The {@code command} enum of the schema. */
    public enum Name {
        PAUSE,
        RESUME,
        CANCEL,
        SCAN_NOW,
        RELEASE_VERIFY,
        GC;

        /** The text of the schema, for example {@code scan-now}. */
        public String wire() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }

        static Optional<Name> fromWire(String text) {
            for (Name name : values()) {
                if (name.wire().equals(text)) {
                    return Optional.of(name);
                }
            }
            return Optional.empty();
        }
    }

    /** The result of {@link #parse}. */
    public sealed interface Parsed {}

    /** A document that satisfies the schema. */
    public record Valid(OperatorCommand command) implements Parsed {}

    /**
     * A document that does not. {@code id} and {@code command} are present when they could be read and are safe to
     * record (a well-formed id, a command text of at most 40 characters).
     */
    public record Invalid(Optional<String> id, Optional<String> command, String reason) implements Parsed {}

    static final int MAX_ECHO = 40;

    private static final Pattern ID = Pattern.compile("^[0-7][0-9A-HJKMNP-TV-Z]{25}$");
    private static final Pattern BUG_ID = Pattern.compile("^JDK-[0-9]{7,}$");
    private static final Set<String> FIELDS = Set.of("schema", "id", "ts", "command", "args");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Whether {@code text} is a command id (a ULID, first character {@code 0} to {@code 7}). */
    public static boolean isId(String text) {
        return ID.matcher(text).matches();
    }

    public static Parsed parse(String json) {
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (JsonProcessingException e) {
            return invalid(Optional.empty(), Optional.empty(), "not valid JSON");
        }
        if (root == null || !root.isObject()) {
            return invalid(Optional.empty(), Optional.empty(), "not a JSON object");
        }
        Optional<String> id = text(root, "id").filter(OperatorCommand::isId);
        Optional<String> commandText = text(root, "command").map(t -> t.length() > MAX_ECHO ? t.substring(0, MAX_ECHO) : t);

        Iterator<String> names = root.fieldNames();
        while (names.hasNext()) {
            if (!FIELDS.contains(names.next())) {
                return invalid(id, commandText, "unknown field");
            }
        }
        for (String required : FIELDS) {
            if (!root.has(required)) {
                return invalid(id, commandText, "missing field: " + required);
            }
        }
        if (!text(root, "schema").filter(SCHEMA::equals).isPresent()) {
            return invalid(id, commandText, "schema is not " + SCHEMA);
        }
        if (id.isEmpty()) {
            return invalid(id, commandText, "id is not a ULID");
        }
        Optional<Instant> ts = text(root, "ts").flatMap(OperatorCommand::instant);
        if (ts.isEmpty()) {
            return invalid(id, commandText, "ts is not a date-time");
        }
        Optional<Name> name = text(root, "command").flatMap(Name::fromWire);
        if (name.isEmpty()) {
            return invalid(id, commandText, "unknown command");
        }
        JsonNode args = root.get("args");
        if (!args.isObject()) {
            return invalid(id, commandText, "args is not an object");
        }
        return switch (name.get()) {
            case CANCEL -> {
                Optional<String> bug = exactly(args, "bug_id");
                if (bug.isEmpty() || !BUG_ID.matcher(bug.get()).matches()) {
                    yield invalid(id, commandText, "cancel needs args.bug_id (JDK-<digits>) and nothing else");
                }
                yield valid(id.get(), ts.get(), name.get(), Map.of("bug_id", bug.get()));
            }
            case RELEASE_VERIFY -> {
                Optional<String> tag = text(args, "tag").filter(t -> !t.isEmpty());
                Optional<String> branch = text(args, "branch").filter(b -> b.startsWith("release/") && b.length() > "release/".length());
                if (args.size() != 2 || tag.isEmpty() || branch.isEmpty()) {
                    yield invalid(id, commandText, "release-verify needs args.tag and args.branch (release/...) and nothing else");
                }
                yield valid(id.get(), ts.get(), name.get(), Map.of("tag", tag.get(), "branch", branch.get()));
            }
            case PAUSE, RESUME, SCAN_NOW, GC -> args.isEmpty()
                    ? valid(id.get(), ts.get(), name.get(), Map.of())
                    : invalid(id, commandText, name.get().wire() + " takes no args");
        };
    }

    private static Parsed valid(String id, Instant ts, Name name, Map<String, String> args) {
        return new Valid(new OperatorCommand(id, ts, name, args));
    }

    private static Parsed invalid(Optional<String> id, Optional<String> command, String reason) {
        return new Invalid(id, command, reason);
    }

    private static Optional<String> text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? Optional.of(value.asText()) : Optional.empty();
    }

    /** The text of {@code field} if it is the only field of {@code args}. */
    private static Optional<String> exactly(JsonNode args, String field) {
        return args.size() == 1 ? text(args, field) : Optional.empty();
    }

    private static Optional<Instant> instant(String text) {
        try {
            return Optional.of(OffsetDateTime.parse(text).toInstant());
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }
}
