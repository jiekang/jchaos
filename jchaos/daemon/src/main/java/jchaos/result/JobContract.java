package jchaos.result;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.Error;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import jchaos.config.Confidence;
import jchaos.model.JobKind;

/**
 * Schema validation of {@code job.json} and {@code result.json} (JSON Schema draft 2020-12, architecture 7.3, 14.3).
 * The two schemas are the files of {@code jchaos/skills/jchaos-job-contract/}, copied onto the classpath under
 * {@code /schemas/} at build time, so the agent and the daemon read the same text. Only the checks that a schema can
 * express are done here; {@link ResultChecker} adds the others.
 */
public final class JobContract {

    static final String JOB_SCHEMA_RESOURCE = "/schemas/job.schema.json";
    static final String RESULT_SCHEMA_RESOURCE = "/schemas/result.schema.json";

    /** Longest message of one violation that is returned: reasons go to events and logs, never to GitHub. */
    private static final int MAX_MESSAGE = 200;
    /** Larger documents are refused before parsing: an agent controls this file. */
    static final int MAX_DOCUMENT_BYTES = 1 << 20;

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final class Schemas {
        static final Schema JOB = load(JOB_SCHEMA_RESOURCE);
        static final Schema RESULT = load(RESULT_SCHEMA_RESOURCE);
    }

    private JobContract() {}

    /** Violations of the {@code job.json} schema, empty if valid. */
    public static List<String> validateJob(String json) {
        return validate(Schemas.JOB, json);
    }

    /** Violations of the {@code result.json} schema, empty if valid. */
    public static List<String> validateResult(String json) {
        return validate(Schemas.RESULT, json);
    }

    /**
     * Parses a {@code result.json} that is valid according to {@link #validateResult}.
     *
     * @throws IllegalArgumentException if the text is not valid JSON or not a valid result
     */
    public static JobResult parseResult(String json) {
        List<String> problems = validateResult(json);
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException("invalid result: " + problems.get(0));
        }
        return toResult(readTree(json));
    }

    private static List<String> validate(Schema schema, String json) {
        if (json.length() > MAX_DOCUMENT_BYTES) {
            return List.of("document is larger than " + MAX_DOCUMENT_BYTES + " bytes");
        }
        // Strictly one JSON value: a parse error must not be hidden by the validator.
        try {
            JsonNode tree = JSON.readTree(json);
            if (tree == null || !tree.isObject()) {
                return List.of("document is not a JSON object");
            }
        } catch (IOException e) {
            return List.of("document is not valid JSON");
        }
        List<String> problems = new ArrayList<>();
        for (Error error : schema.validate(json, InputFormat.JSON)) {
            problems.add(describe(error));
        }
        return problems;
    }

    private static String describe(Error error) {
        String text = error.getInstanceLocation() + ": " + error.getMessage();
        return text.length() <= MAX_MESSAGE ? text : text.substring(0, MAX_MESSAGE) + "...";
    }

    private static Schema load(String resource) {
        try (InputStream stream = JobContract.class.getResourceAsStream(resource)) {
            if (stream == null) {
                throw new IllegalStateException("schema missing from the classpath: " + resource);
            }
            ObjectNode schema = (ObjectNode) JSON.readTree(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
            // The schemas name themselves "jchaos.job.v1", which is not an absolute IRI and so not a valid $id for
            // the validator. The file is not changed (the agent reads the same file); the identifier is made a URN
            // here, so nothing is ever resolved over the network.
            schema.put("$id", "urn:jchaos:" + schema.get("$id").asText());
            return SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.writeValueAsString(schema), InputFormat.JSON);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static JsonNode readTree(String json) {
        try {
            return JSON.readTree(json);
        } catch (IOException e) {
            throw new IllegalArgumentException("not valid JSON", e);
        }
    }

    private static JobResult toResult(JsonNode node) {
        List<JobResult.Prerequisite> prerequisites = new ArrayList<>();
        for (JsonNode item : node.path("prerequisites")) {
            prerequisites.add(new JobResult.Prerequisite(item.get("bug_id").asText(), text(item, "commit")));
        }
        List<String> adaptations = new ArrayList<>();
        node.path("adaptations").forEach(item -> adaptations.add(item.asText()));
        List<JobResult.Finding> findings = new ArrayList<>();
        for (JsonNode item : node.path("findings")) {
            findings.add(new JobResult.Finding(
                    item.get("severity").asText(), item.get("file").asText(), item.get("note").asText()));
        }
        List<JobResult.Failure> failures = new ArrayList<>();
        for (JsonNode item : node.path("failures")) {
            failures.add(new JobResult.Failure(
                    item.get("job").asText(),
                    Verdict.fromWire(item.get("verdict").asText()),
                    FailureCategory.fromWire(item.get("category").asText()),
                    item.get("evidence").asText(),
                    item.get("note").asText()));
        }
        Optional<JobResult.Build> build = node.has("build")
                ? Optional.of(new JobResult.Build(node.get("build").get("status").asText(), text(node.get("build"), "log")))
                : Optional.empty();
        Optional<JobResult.Tests> tests = Optional.empty();
        if (node.has("tests")) {
            JsonNode t = node.get("tests");
            List<String> targets = new ArrayList<>();
            t.path("targets").forEach(item -> targets.add(item.asText()));
            tests = Optional.of(new JobResult.Tests(t.get("status").asText(), targets, text(t, "log")));
        }
        return new JobResult(
                JobKind.fromWire(node.get("kind").asText()),
                node.get("bug_id").asText(),
                Outcome.valueOf(node.get("outcome").asText()),
                node.has("security") ? Optional.of(node.get("security").asBoolean()) : Optional.empty(),
                prerequisites,
                text(node, "head_sha"),
                node.get("summary").asText(),
                adaptations,
                build,
                tests,
                findings,
                node.has("confidence") ? Optional.of(Confidence.valueOf(node.get("confidence").asText())) : Optional.empty(),
                failures);
    }

    private static Optional<String> text(JsonNode node, String field) {
        return node.has(field) ? Optional.of(node.get(field).asText()) : Optional.empty();
    }
}
