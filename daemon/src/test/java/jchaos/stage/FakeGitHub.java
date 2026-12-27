package jchaos.stage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A GitHub for the stage tests: a WireMock server whose responses come from a small in-memory model of the
 * <em>ledger</em> API only (issues, comments, issue labels, repository labels, open PRs). It is stateful, so the
 * daemon's read-after-write lookups (find by marker, find by title) behave as on GitHub. Every other endpoint, such as
 * a git ref, a PR creation, a review or a merge, is answered with 404 and remembered in {@link #unrouted()}, so a test
 * can prove that nothing but ledger writes reached GitHub: WireMock's own request journal is the evidence.
 */
public final class FakeGitHub implements AutoCloseable {

    private static final String REPO = "/repos/jiekang/jchaos";
    private static final String TIMESTAMP = "2026-12-02T12:00:00Z";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final WireMockServer server;
    private final Model model = new Model();

    public FakeGitHub() {
        server = new WireMockServer(WireMockConfiguration.options().dynamicPort().extensions(model));
        server.start();
        server.stubFor(WireMock.any(WireMock.anyUrl()).willReturn(WireMock.aResponse().withStatus(404)));
    }

    public String baseUrl() {
        return server.baseUrl();
    }

    @Override
    public void close() {
        server.stop();
    }

    // ---- what a test reads back

    /** Every request that reached the server, as {@code METHOD path} without the query. */
    public List<String> requests() {
        return server.getAllServeEvents().reversed().stream().map(FakeGitHub::describe).toList();
    }

    /** The requests that change something ({@code POST}, {@code PUT}, {@code PATCH}, {@code DELETE}). */
    public List<String> writes() {
        return requests().stream().filter(r -> !r.startsWith("GET ") && !r.startsWith("HEAD ")).toList();
    }

    /** Requests the model has no route for. Never expected in a stage run. */
    public List<String> unrouted() {
        synchronized (model) {
            return List.copyOf(model.unrouted);
        }
    }

    public List<JsonNode> issues() {
        synchronized (model) {
            return model.issues.values().stream().<JsonNode>map(ObjectNode::deepCopy).toList();
        }
    }

    public Optional<JsonNode> issueTitled(String title) {
        return issues().stream().filter(i -> title.equals(i.path("title").asText())).findFirst();
    }

    /** The candidate issue whose title contains {@code bugId}. */
    public Optional<JsonNode> candidateIssue(String bugId) {
        return issues().stream()
                .filter(i -> i.path("title").asText().startsWith("[backport] " + bugId + ":"))
                .findFirst();
    }

    public static Set<String> labelsOf(JsonNode issue) {
        Set<String> labels = new LinkedHashSet<>();
        issue.path("labels").forEach(l -> labels.add(l.path("name").asText()));
        return labels;
    }

    public List<String> commentBodies(int issueNumber) {
        synchronized (model) {
            return model.comments.getOrDefault(issueNumber, List.of()).stream()
                    .map(c -> c.path("body").asText())
                    .toList();
        }
    }

    private static String describe(ServeEvent event) {
        String url = event.getRequest().getUrl();
        int query = url.indexOf('?');
        return event.getRequest().getMethod().getName() + " " + (query < 0 ? url : url.substring(0, query));
    }

    /** The routes. All state is guarded by the monitor of this object. */
    private static final class Model implements ResponseDefinitionTransformerV2 {

        final Map<Integer, ObjectNode> issues = new LinkedHashMap<>();
        final Map<Integer, List<ObjectNode>> comments = new HashMap<>();
        final Set<String> labels = new LinkedHashSet<>();
        final List<String> unrouted = new ArrayList<>();
        private int nextIssue = 1;
        private long nextComment = 1000;

        @Override
        public String getName() {
            return "fake-github";
        }

        @Override
        public boolean applyGlobally() {
            return true;
        }

        @Override
        public synchronized ResponseDefinition transform(ServeEvent event) {
            String method = event.getRequest().getMethod().getName();
            URI uri = URI.create(event.getRequest().getUrl());
            String body = event.getRequest().getBodyAsString();
            try {
                ResponseDefinition response = route(method, uri, body);
                if (response != null) {
                    return response;
                }
            } catch (JsonProcessingException e) {
                return respond(400, "{\"message\":\"bad json\"}");
            }
            unrouted.add(method + " " + uri.getPath());
            return respond(404, "{\"message\":\"Not Found\"}");
        }

        private ResponseDefinition route(String method, URI uri, String body) throws JsonProcessingException {
            String path = uri.getPath();
            if (!path.startsWith(REPO + "/")) {
                return null;
            }
            String[] segments = path.substring(REPO.length() + 1).split("/");
            Map<String, String> query = query(uri.getRawQuery());
            switch (segments[0]) {
                case "issues":
                    return issues(method, segments, query, body);
                case "labels":
                    return labels(method, segments, body);
                case "pulls":
                    return segments.length == 1 && method.equals("GET") ? respond(200, "[]") : null;
                default:
                    return null;
            }
        }

        private ResponseDefinition issues(String method, String[] segments, Map<String, String> query, String body)
                throws JsonProcessingException {
            if (segments.length == 1) {
                if (method.equals("GET")) {
                    return respond(200, list(query));
                }
                if (method.equals("POST")) {
                    return respond(201, create(JSON.readTree(body)).toString());
                }
                return null;
            }
            int number = Integer.parseInt(segments[1]);
            ObjectNode issue = issues.get(number);
            if (segments.length == 2) {
                if (issue == null) {
                    return respond(404, "{\"message\":\"Not Found\"}");
                }
                if (method.equals("GET")) {
                    return respond(200, issue.toString());
                }
                if (method.equals("PATCH")) {
                    update(issue, JSON.readTree(body));
                    return respond(200, issue.toString());
                }
                return null;
            }
            if (issue == null) {
                return respond(404, "{\"message\":\"Not Found\"}");
            }
            if (segments.length == 3 && segments[2].equals("labels") && method.equals("PUT")) {
                issue.set("labels", labelObjects(JSON.readTree(body).path("labels")));
                return respond(200, issue.path("labels").toString());
            }
            if (segments.length == 3 && segments[2].equals("comments")) {
                List<ObjectNode> thread = comments.computeIfAbsent(number, n -> new ArrayList<>());
                if (method.equals("GET")) {
                    ArrayNode array = JSON.createArrayNode();
                    thread.forEach(array::add);
                    return respond(200, array.toString());
                }
                if (method.equals("POST")) {
                    ObjectNode comment = JSON.createObjectNode();
                    comment.put("id", nextComment++);
                    comment.put("body", JSON.readTree(body).path("body").asText());
                    thread.add(comment);
                    return respond(201, comment.toString());
                }
            }
            return null;
        }

        private ResponseDefinition labels(String method, String[] segments, String body) throws JsonProcessingException {
            if (segments.length != 1) {
                return null;
            }
            if (method.equals("GET")) {
                ArrayNode array = JSON.createArrayNode();
                labels.forEach(name -> array.addObject().put("name", name));
                return respond(200, array.toString());
            }
            if (method.equals("POST")) {
                String name = JSON.readTree(body).path("name").asText();
                if (!labels.add(name)) {
                    return respond(422, "{\"message\":\"Validation Failed\"}");
                }
                return respond(201, JSON.createObjectNode().put("name", name).toString());
            }
            return null;
        }

        private String list(Map<String, String> query) {
            Set<String> wanted = new LinkedHashSet<>();
            if (query.containsKey("labels")) {
                wanted.addAll(List.of(query.get("labels").split(",")));
            }
            List<ObjectNode> found = new ArrayList<>();
            for (ObjectNode issue : issues.values()) {
                if (labelsOf(issue).containsAll(wanted)) {
                    found.add(issue);
                }
            }
            if ("desc".equals(query.get("direction"))) {
                found = found.reversed();
            }
            ArrayNode array = JSON.createArrayNode();
            found.forEach(array::add);
            return array.toString();
        }

        private ObjectNode create(JsonNode payload) {
            int number = nextIssue++;
            ObjectNode issue = JSON.createObjectNode();
            issue.put("number", number);
            issue.put("title", payload.path("title").asText());
            issue.put("body", payload.path("body").asText());
            issue.put("state", "open");
            issue.set("labels", labelObjects(payload.path("labels")));
            issue.put("updated_at", TIMESTAMP);
            issues.put(number, issue);
            return issue;
        }

        private static void update(ObjectNode issue, JsonNode payload) {
            if (payload.has("title")) {
                issue.put("title", payload.get("title").asText());
            }
            if (payload.has("body")) {
                issue.put("body", payload.get("body").asText());
            }
            if (payload.has("state")) {
                issue.put("state", payload.get("state").asText());
            }
            if (payload.has("state_reason")) {
                issue.put("state_reason", payload.get("state_reason").asText());
            }
        }

        private static ArrayNode labelObjects(JsonNode names) {
            ArrayNode array = JSON.createArrayNode();
            names.forEach(name -> array.addObject().put("name", name.isTextual() ? name.asText() : name.path("name").asText()));
            return array;
        }

        private static Map<String, String> query(String raw) {
            Map<String, String> query = new HashMap<>();
            if (raw != null) {
                for (String pair : raw.split("&")) {
                    int eq = pair.indexOf('=');
                    if (eq > 0) {
                        query.put(
                                URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                                URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
                    }
                }
            }
            return query;
        }

        private static ResponseDefinition respond(int status, String body) {
            return ResponseDefinitionBuilder.responseDefinition()
                    .withStatus(status)
                    .withHeader("Content-Type", "application/json")
                    .withBody(body)
                    .build();
        }
    }
}
