package jchaos.podman;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import jchaos.config.PrivateFiles;
import jchaos.config.Secrets;
import jchaos.git.Mount;
import jchaos.git.ProcessException;
import jchaos.git.ProcessResult;
import jchaos.git.ProcessRunner;
import jchaos.git.ProcessSpec;
import jchaos.github.GitHubCredentials;
import jchaos.github.PatCredentials;
import jchaos.ops.SecretRedactor;

/**
 * {@link PodmanClient} on the {@code podman} command line, run only through {@link ProcessRunner}. Every call has an
 * explicit timeout. The Bob key reaches {@code podman run} through the environment of the {@code podman} process
 * ({@link ProcessSpec#withSecretEnv}) and is named on the command line as {@code --env BOB_API_KEY}.
 *
 * <p><b>Inspect output is not secret-free.</b> {@code podman inspect} prints the value of {@code --env BOB_API_KEY} in
 * {@code Config.Env}. {@link #inspectJson} therefore parses the JSON, blanks the credential entries of every
 * {@code Env} array and masks the configured secret values in every string, then writes the JSON again.
 *
 * <p>No time rule lives here, so there is no {@code Clock}: timestamps come from Podman and are only parsed.
 */
@ApplicationScoped
public class CliPodmanClient implements PodmanClient {

    // ---- the container contract (architecture 7.2); the order of the arguments is pinned by golden tests

    static final String AGENT_USERNS = "--userns=keep-id:uid=1001,gid=1001";
    static final String HOME = "/home/agent";
    static final String WORKSPACE = "/workspace";
    /**
     * World-writable with the sticky bit: {@code --tmpfs} accepts no {@code uid=} or {@code gid=}, and a tmpfs with
     * {@code mode=0700} or {@code 0755} is owned by root and unusable for uid 1001.
     */
    static final String TMPFS_OPTIONS = ":rw,nosuid,mode=1777";
    static final String BOB_API_KEY = "BOB_API_KEY";

    static final Duration RUN_TIMEOUT = Duration.ofSeconds(120);
    static final Duration QUICK_TIMEOUT = Duration.ofSeconds(30);
    static final Duration SLOW_TIMEOUT = Duration.ofSeconds(60);
    /** {@code curl --max-time} of the egress check, below {@link #SLOW_TIMEOUT} of the container that runs it. */
    static final int EGRESS_CURL_SECONDS = 15;
    /** Bounds the memory taken by {@code podman logs}: 16 MiB per stream. */
    static final int MAX_LOG_BYTES = 16 << 20;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern CONTAINER_REF = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]*");
    private static final Pattern CONTAINER_ID = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern IMAGE_REF = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/:@-]*");
    private static final Pattern LABEL_KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?");
    private static final Set<String> SECRET_ENV_NAMES = Set.of(
            "BOB_API_KEY",
            "GITHUB_API_KEY",
            "GITHUB_APP_CLIENT_ID",
            "GITHUB_APP_INSTALLATION_ID",
            "GITHUB_APP_PRIVATE_KEY_FILE");
    private static final String MASK = SecretRedactor.MASK;

    private final ProcessRunner runner;
    private final Secrets secrets;
    private final GitHubCredentials credentials;

    public CliPodmanClient(ProcessRunner runner, Secrets secrets) {
        this(runner, secrets, new PatCredentials(secrets));
    }

    @Inject
    public CliPodmanClient(ProcessRunner runner, Secrets secrets, GitHubCredentials credentials) {
        this.runner = runner;
        this.secrets = secrets;
        this.credentials = credentials;
    }

    // ---- run

    /** The exact {@code podman run} arguments of {@code spec}, without the executable. Public to the package for the golden tests. */
    static List<String> runArguments(ContainerSpec spec) {
        List<String> args = new ArrayList<>(List.of(
                "run", "--detach", "--pull=never", "--name", spec.name(),
                "--label", PodmanClient.LABEL_JOB_ID + "=" + spec.jobId(),
                "--label", PodmanClient.LABEL_BUG_ID + "=" + spec.bugId(),
                "--label", PodmanClient.LABEL_KIND + "=" + spec.kind().wire(),
                AGENT_USERNS,
                "--read-only",
                "--tmpfs", "/tmp" + TMPFS_OPTIONS,
                "--tmpfs", HOME + TMPFS_OPTIONS,
                "--cap-drop=ALL",
                "--security-opt=no-new-privileges",
                "--cpus", Integer.toString(spec.cpus()),
                "--memory", spec.memoryGb() + "g",
                "--pids-limit", Integer.toString(spec.pidsLimit()),
                "--network", spec.network().orElse("none"),
                "--workdir", WORKSPACE,
                "--env", "HOME=" + HOME));
        new TreeMap<>(spec.env()).forEach((key, value) -> {
            args.add("--env");
            args.add(key + "=" + value);
        });
        if (spec.passBobApiKey()) {
            args.add("--env");
            args.add(BOB_API_KEY);
        }
        for (Mount mount : spec.mounts()) {
            args.add("--volume");
            // z: every bind mount needs the shared SELinux label, or the container gets "Permission denied".
            args.add(mount.hostPath() + ":" + mount.containerPath() + (mount.readOnly() ? ":ro,z" : ":z"));
        }
        args.add(spec.image());
        return args;
    }

    @Override
    public String run(ContainerSpec spec) {
        ProcessSpec process = podman(RUN_TIMEOUT, runArguments(spec));
        if (spec.passBobApiKey()) {
            String key = secrets.bobApiKey();
            if (key == null || key.isBlank()) {
                throw new IllegalStateException(BOB_API_KEY + " is not set");
            }
            process = process.withSecretEnv(BOB_API_KEY, key);
        }
        String id = checked(process).stdout().strip();
        if (!CONTAINER_ID.matcher(id).matches()) {
            throw new IllegalStateException("podman run did not print a container id");
        }
        return id;
    }

    // ---- inspect

    @Override
    public Optional<ContainerState> inspect(String containerNameOrId) {
        return inspectNode(containerNameOrId).map(CliPodmanClient::toState);
    }

    @Override
    public Optional<String> inspectJson(String containerNameOrId) {
        Optional<ProcessResult> result = inspectResult(containerNameOrId);
        if (result.isEmpty()) {
            return Optional.empty();
        }
        JsonNode root = parse(result.get().stdout(), "podman inspect");
        SecretRedactor redactor = redactor();
        JsonNode redacted = redact(root, redactor);
        try {
            return Optional.of(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(redacted) + "\n");
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot write the inspect JSON");
        }
    }

    private Optional<JsonNode> inspectNode(String containerNameOrId) {
        Optional<ProcessResult> result = inspectResult(containerNameOrId);
        if (result.isEmpty()) {
            return Optional.empty();
        }
        JsonNode root = parse(result.get().stdout(), "podman inspect");
        if (!root.isArray() || root.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(root.get(0));
    }

    /** The result of {@code podman container inspect}, or empty if there is no such container. */
    private Optional<ProcessResult> inspectResult(String containerNameOrId) {
        ProcessSpec spec = podman(QUICK_TIMEOUT, List.of("container", "inspect", requireContainerRef(containerNameOrId)));
        ProcessResult result = runner.run(spec);
        if (result.success()) {
            return Optional.of(result);
        }
        if (!result.timedOut() && mentions(result, "no such container")) {
            return Optional.empty();
        }
        throw failure(spec, result);
    }

    private static ContainerState toState(JsonNode container) {
        JsonNode state = container.path("State");
        boolean running = state.path("Running").asBoolean(false);
        Optional<Instant> started = instant(state.path("StartedAt"));
        Optional<Instant> finished = instant(state.path("FinishedAt"));
        // A container that has not exited (created, or running) has no exit code yet: Podman reports 0 and the zero time.
        boolean exited = !running && finished.isPresent();
        Map<String, String> labels = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : container.path("Config").path("Labels").properties()) {
            if (entry.getValue().isTextual()) {
                labels.put(entry.getKey(), entry.getValue().asText());
            }
        }
        String name = container.path("Name").asText("");
        return new ContainerState(
                container.path("Id").asText(""),
                name.startsWith("/") ? name.substring(1) : name,
                running,
                exited ? OptionalInt.of(state.path("ExitCode").asInt()) : OptionalInt.empty(),
                state.path("OOMKilled").asBoolean(false),
                started,
                finished,
                labels);
    }

    /** An RFC 3339 time with an offset; Go's zero time ({@code 0001-01-01T00:00:00Z}) and an absent value are empty. */
    private static Optional<Instant> instant(JsonNode node) {
        if (!node.isTextual() || node.asText().isBlank()) {
            return Optional.empty();
        }
        try {
            Instant instant = OffsetDateTime.parse(node.asText()).toInstant();
            return instant.isBefore(Instant.parse("1970-01-01T00:00:00Z")) ? Optional.empty() : Optional.of(instant);
        } catch (DateTimeParseException e) {
            throw new IllegalStateException("podman inspect returned a time that cannot be read");
        }
    }

    // ---- kill, remove, logs, list

    @Override
    public void kill(String containerNameOrId) {
        String ref = requireContainerRef(containerNameOrId);
        ProcessSpec kill = podman(QUICK_TIMEOUT, List.of("kill", "--signal", "SIGKILL", ref));
        ProcessResult result = runner.run(kill);
        if (result.success()) {
            return;
        }
        if (result.timedOut()) {
            throw failure(kill, result);
        }
        // Idempotent: a container that is gone, or that is not running any more, is what the caller wanted.
        Optional<ContainerState> state = inspect(ref);
        if (state.isEmpty() || !state.get().running()) {
            return;
        }
        throw failure(kill, result);
    }

    @Override
    public void remove(String containerNameOrId) {
        checked(podman(SLOW_TIMEOUT, List.of("rm", "--force", "--ignore", requireContainerRef(containerNameOrId))));
    }

    @Override
    public void saveLogs(String containerNameOrId, Path target) {
        String ref = requireContainerRef(containerNameOrId);
        ProcessSpec logs = withMaxOutput(podman(SLOW_TIMEOUT, List.of("logs", ref)), MAX_LOG_BYTES);
        String bob = secretValue(secrets::bobApiKey);
        if (bob != null) {
            // Also masked by the runner, which cuts no secret in half at the output limit.
            logs = logs.withSecretEnv(BOB_API_KEY, bob);
        }
        ProcessResult result = runner.run(logs);
        if (!result.success()) {
            throw failure(logs, result);
        }
        SecretRedactor redactor = redactor();
        // Stdout, then stderr. A container's own output is untrusted: it is masked before it reaches a file.
        byte[] content = (redactor.redact(result.stdout()) + redactor.redact(result.stderr())).getBytes(StandardCharsets.UTF_8);
        writePrivately(target, content);
    }

    /**
     * Writes a new file next to {@code target} with mode 0600 and renames it over {@code target}. The directory of a job is
     * mounted into the container, so {@code target} can be a symbolic link planted by the agent: the rename replaces the
     * link itself and nothing is written through it.
     */
    private static void writePrivately(Path target, byte[] content) {
        Path absolute = target.toAbsolutePath();
        Path temporary = absolute.resolveSibling(absolute.getFileName() + ".tmp-" + Long.toHexString(System.nanoTime()));
        try {
            try (OutputStream out = Channels.newOutputStream(Files.newByteChannel(
                    temporary, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), PrivateFiles.fileAttribute()))) {
                out.write(content);
            }
            Files.move(temporary, absolute, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw new UncheckedIOException("cannot write the container log", e);
        }
    }

    @Override
    public List<ContainerState> listJobContainers() {
        ProcessResult list = checked(podman(QUICK_TIMEOUT, List.of(
                "ps", "--all", "--quiet", "--no-trunc", "--filter", "label=" + PodmanClient.LABEL_JOB_ID)));
        List<ContainerState> states = new ArrayList<>();
        for (String line : list.stdout().split("\n")) {
            String id = line.strip();
            if (id.isEmpty()) {
                continue;
            }
            if (!CONTAINER_ID.matcher(id).matches()) {
                throw new IllegalStateException("podman ps returned something that is not a container id");
            }
            inspect(id).ifPresent(states::add); // one that vanished between ps and inspect is gone: skipped
        }
        return List.copyOf(states);
    }

    // ---- images

    @Override
    public boolean imageExists(String image) {
        ProcessSpec exists = podman(QUICK_TIMEOUT, List.of("image", "exists", requireImage(image)));
        ProcessResult result = runner.run(exists);
        if (result.success()) {
            return true;
        }
        if (!result.timedOut() && result.exitCode() == 1) {
            return false;
        }
        throw failure(exists, result);
    }

    @Override
    public Optional<String> imageLabel(String image, String label) {
        if (label == null || !LABEL_KEY.matcher(label).matches()) {
            throw new IllegalArgumentException("not a label name");
        }
        ProcessSpec inspect = podman(QUICK_TIMEOUT, List.of("image", "inspect", requireImage(image)));
        ProcessResult result = runner.run(inspect);
        if (!result.success()) {
            if (!result.timedOut() && (mentions(result, "no such image") || mentions(result, "image not known"))) {
                return Optional.empty();
            }
            throw failure(inspect, result);
        }
        JsonNode root = parse(result.stdout(), "podman image inspect");
        JsonNode first = root.isArray() && !root.isEmpty() ? root.get(0) : JSON.nullNode();
        for (JsonNode labels : List.of(first.path("Config").path("Labels"), first.path("Labels"))) {
            JsonNode value = labels.path(label);
            if (value.isTextual()) {
                return Optional.of(value.asText());
            }
        }
        return Optional.empty();
    }

    @Override
    public boolean podmanWorks() {
        try {
            return runner.run(podman(QUICK_TIMEOUT, List.of("info"))).success();
        } catch (ProcessException e) {
            return false; // podman is not installed or cannot start
        }
    }

    // ---- egress check

    @Override
    public EgressCheck checkEgress(
            String image, String networkName, String proxyUrl, String allowedHost, String deniedHost) {
        requireImage(image);
        requireNetwork(networkName);
        String proxy = requireProxyUrl(proxyUrl);
        requireHost(allowedHost);
        requireHost(deniedHost);

        // A network that is not internal would let the probes reach the outside: no container is started on it.
        if (!isInternal(networkName)) {
            return new EgressCheck(false, false, false);
        }
        int allowed = probe(image, networkName, proxy, allowedHost);
        int denied = probe(image, networkName, proxy, deniedHost);
        // 125 to 127: Podman or the container failed to start curl (for example the image has no curl). That says nothing
        // about the proxy, so it counts as neither reachable nor refused.
        return new EgressCheck(true, allowed == 0, denied != 0 && !startFailure(denied));
    }

    private boolean isInternal(String networkName) {
        ProcessSpec inspect = podman(QUICK_TIMEOUT, List.of("network", "inspect", networkName));
        ProcessResult result = runner.run(inspect);
        if (result.timedOut()) {
            throw failure(inspect, result);
        }
        if (!result.success()) {
            return false; // no such network
        }
        JsonNode root = parse(result.stdout(), "podman network inspect");
        return root.isArray() && !root.isEmpty() && root.get(0).path("internal").asBoolean(false);
    }

    /** One short-lived container that fetches the head of {@code https://<host>/} through the proxy; its exit code. */
    private int probe(String image, String networkName, String proxy, String host) {
        ProcessSpec spec = podman(SLOW_TIMEOUT, List.of(
                "run", "--rm", "--pull=never",
                "--network", networkName,
                "--read-only",
                "--cap-drop=ALL",
                "--security-opt=no-new-privileges",
                "--env", "HTTPS_PROXY=" + proxy,
                "--env", "https_proxy=" + proxy,
                "--entrypoint", "curl",
                image,
                "--silent", "--show-error", "--head", "--max-time", Integer.toString(EGRESS_CURL_SECONDS),
                "--output", "/dev/null",
                "https://" + host + "/"));
        ProcessResult result = runner.run(spec);
        return result.timedOut() ? -1 : result.exitCode();
    }

    private static boolean startFailure(int exitCode) {
        return exitCode == -1 || exitCode == 125 || exitCode == 126 || exitCode == 127;
    }

    // ---- validation of the values that become arguments

    private static String requireContainerRef(String ref) {
        if (ref == null || !CONTAINER_REF.matcher(ref).matches()) {
            throw new IllegalArgumentException("not a container name or id");
        }
        return ref;
    }

    private static String requireImage(String image) {
        if (image == null || !IMAGE_REF.matcher(image).matches()) {
            throw new IllegalArgumentException("not an image name");
        }
        return image;
    }

    private static void requireNetwork(String network) {
        if (network == null || !CONTAINER_REF.matcher(network).matches()) {
            throw new IllegalArgumentException("not a network name");
        }
    }

    private static void requireHost(String host) {
        if (host == null || !HOST.matcher(host).matches()) {
            throw new IllegalArgumentException("not a host name");
        }
    }

    /** {@code http} or {@code https} with a host, an optional port and no credentials, path, query or fragment. */
    private static String requireProxyUrl(String url) {
        try {
            if (url == null || url.chars().anyMatch(c -> c <= ' ' || c == 0x7f)) {
                throw new IllegalArgumentException("not a proxy URL");
            }
            URI uri = new URI(url);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            boolean plainPath = uri.getRawPath() == null || uri.getRawPath().isEmpty() || uri.getRawPath().equals("/");
            if (!(scheme.equals("http") || scheme.equals("https")) || uri.getHost() == null
                    || !HOST.matcher(uri.getHost()).matches() || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null || uri.getRawFragment() != null || !plainPath
                    || uri.getAuthority().contains("@")) {
                throw new IllegalArgumentException("not a proxy URL: it must be http or https with a host and no credentials");
            }
            return url;
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("not a proxy URL");
        }
    }

    // ---- processes

    private static ProcessSpec podman(Duration timeout, List<String> arguments) {
        List<String> command = new ArrayList<>(arguments.size() + 1);
        command.add("podman");
        command.addAll(arguments);
        return ProcessSpec.of(timeout, command.toArray(String[]::new));
    }

    private static ProcessSpec withMaxOutput(ProcessSpec spec, int maxOutputBytes) {
        return new ProcessSpec(
                spec.command(), spec.workingDir(), spec.env(), spec.secretEnvNames(), spec.stdin(), spec.timeout(), maxOutputBytes);
    }

    /** Runs the command and requires success, naming the command line but never its output. */
    private ProcessResult checked(ProcessSpec spec) {
        ProcessResult result = runner.run(spec);
        if (!result.success()) {
            throw failure(spec, result);
        }
        return result;
    }

    private static ProcessException failure(ProcessSpec spec, ProcessResult result) {
        return new ProcessException(
                (result.timedOut() ? "timed out after " + spec.timeout() : "exit " + result.exitCode()) + ": " + spec.describe(),
                result);
    }

    private static boolean mentions(ProcessResult result, String text) {
        return result.stderr().toLowerCase(Locale.ROOT).contains(text);
    }

    // ---- redaction

    private SecretRedactor redactor() {
        List<String> values = new ArrayList<>();
        String bob = secretValue(secrets::bobApiKey);
        if (bob != null) {
            values.add(bob);
        }
        try {
            for (String value : credentials.secretValues()) {
                if (value != null && !value.isBlank()) {
                    values.add(value);
                }
            }
        } catch (RuntimeException e) {
            // a missing credential must not stop the redaction of the other one
        }
        return new SecretRedactor(values);
    }

    /** A secret that is set, or null: a missing credential must not stop the redaction of the other one. */
    private static String secretValue(java.util.function.Supplier<String> source) {
        try {
            String value = source.get();
            return value == null || value.isBlank() ? null : value;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static JsonNode parse(String text, String what) {
        try {
            return JSON.readTree(text);
        } catch (JsonProcessingException e) {
            // The message of Jackson can quote the input, which can hold a secret: not passed on.
            throw new IllegalStateException(what + " did not return valid JSON");
        }
    }

    /**
     * Masks the secrets in every string of the document and blanks the credential variables of every {@code Env}
     * array. Working on the parsed document, not on the text, also catches a secret that JSON escaped.
     */
    private static JsonNode redact(JsonNode node, SecretRedactor redactor) {
        if (node.isTextual()) {
            return TextNode.valueOf(redactor.redact(node.asText()));
        }
        if (node instanceof ObjectNode object) {
            List<String> names = new ArrayList<>();
            object.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                JsonNode child = object.get(name);
                object.set(name, name.equals("Env") && child.isArray() ? redactEnv((ArrayNode) child, redactor) : redact(child, redactor));
            }
        } else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                array.set(i, redact(array.get(i), redactor));
            }
        }
        return node;
    }

    private static JsonNode redactEnv(ArrayNode env, SecretRedactor redactor) {
        for (int i = 0; i < env.size(); i++) {
            JsonNode entry = env.get(i);
            String text = entry.isTextual() ? entry.asText() : null;
            int equals = text == null ? -1 : text.indexOf('=');
            if (equals > 0 && SECRET_ENV_NAMES.contains(text.substring(0, equals))) {
                env.set(i, TextNode.valueOf(text.substring(0, equals + 1)));
            } else {
                env.set(i, redact(entry, redactor));
            }
        }
        return env;
    }
}
