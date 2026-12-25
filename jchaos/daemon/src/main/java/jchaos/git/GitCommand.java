package jchaos.git;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import jchaos.model.Ulid;

/**
 * The one factory of {@code git} command lines of the daemon (architecture 9.1 rule 3). Every {@code git} process of
 * the daemon is a {@link ProcessSpec} built here, so the hardening cannot be forgotten at a call site:
 *
 * <ul>
 *   <li>the environment has no global or system configuration ({@code GIT_CONFIG_GLOBAL=/dev/null},
 *       {@code GIT_CONFIG_NOSYSTEM=1}), no prompt, no pager and no optional locks;
 *   <li>the command line disables hooks ({@code core.hooksPath=/dev/null}), the file system monitor, credential
 *       helpers, automatic {@code gc} and {@code maintenance}, and every transport ({@code protocol.allow=never}).
 *       A transport is enabled only by {@link #allowing(Protocol)}, for the commands that need it;
 *   <li>the repository is always named by an explicit {@code --git-dir} that is one of the daemon's own directories:
 *       {@code mirror.git} or {@code intake/<job_id>.git}. A factory for a directory under {@code worktrees/} or
 *       {@code jobs/}, or outside {@code $JCHAOS_HOME}, does not exist, and the working directory of the process is
 *       {@code $JCHAOS_HOME}, so git never discovers a repository by walking up from an agent-controlled place.
 * </ul>
 *
 * <p>Callers still pass the {@code --no-ext-diff} and {@code --no-textconv} options on the commands that take them
 * ({@link GitReader} does). The GitHub token is added only by {@link #withOriginToken(String)} and travels in the
 * environment ({@code GIT_CONFIG_*}), never on the command line.
 */
public final class GitCommand {

    /** The default commit identity of the daemon and of the agents, {@link GitIdentity#DEFAULT} (architecture 9, "Git identity"). */
    public static final String IDENTITY_NAME = "jchaos";

    public static final String IDENTITY_EMAIL = "jchaos@users.noreply.github.com";

    /** {@code $JCHAOS_HOME/mirror.git}. */
    public static final String MIRROR_DIR = "mirror.git";

    /** {@code $JCHAOS_HOME/worktrees}, which holds one directory per job. */
    public static final String WORKTREES_DIR = "worktrees";

    /** {@code $JCHAOS_HOME/intake}, which holds {@code <job_id>.git}. */
    public static final String INTAKE_DIR = "intake";

    /** The git release that contains the 2024 security fixes (architecture 9.1 rule 3). */
    public static final GitVersion MINIMUM_VERSION = new GitVersion(2, 45, 1);

    public static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(2);

    /** A transport that a command may use. Everything else stays disabled. */
    public enum Protocol {
        /** {@code origin} and {@code openjdk/jdk}. */
        HTTPS("https"),
        /** The daemon's own bundle and intake repository and its mirror. */
        FILE("file");

        private final String key;

        Protocol(String key) {
            this.key = key;
        }
    }

    private static final String TOKEN_VALUE = "GIT_CONFIG_VALUE_0";

    private final Path home;
    private final Optional<Path> gitDir;
    private final Set<Protocol> protocols;
    private final Optional<String> originToken;
    private final Optional<GitIdentity> identity;
    private final Duration timeout;
    private final int maxOutputBytes;
    private final List<String> extraConfig;
    private final Optional<Path> workTree;
    private final Map<String, String> extraEnv;

    private GitCommand(
            Path home,
            Optional<Path> gitDir,
            Set<Protocol> protocols,
            Optional<String> originToken,
            Optional<GitIdentity> identity,
            Duration timeout,
            int maxOutputBytes,
            List<String> extraConfig,
            Optional<Path> workTree,
            Map<String, String> extraEnv) {
        this.home = home;
        this.gitDir = gitDir;
        this.protocols = protocols.isEmpty() ? EnumSet.noneOf(Protocol.class) : EnumSet.copyOf(protocols);
        this.originToken = originToken;
        this.identity = identity;
        this.timeout = timeout;
        this.maxOutputBytes = maxOutputBytes;
        this.extraConfig = List.copyOf(extraConfig);
        this.workTree = workTree;
        this.extraEnv = Map.copyOf(extraEnv);
    }

    /** Commands on {@code $JCHAOS_HOME/mirror.git}. */
    public static GitCommand forMirror(Path home) {
        Path absolute = home.toAbsolutePath().normalize();
        return new GitCommand(
                absolute,
                Optional.of(absolute.resolve(MIRROR_DIR)),
                Set.of(),
                Optional.empty(),
                Optional.empty(),
                DEFAULT_TIMEOUT,
                ProcessSpec.DEFAULT_MAX_OUTPUT_BYTES,
                List.of(),
                Optional.empty(),
                Map.of());
    }

    /** Commands on {@code $JCHAOS_HOME/intake/<job_id>.git}. */
    public static GitCommand forIntake(Path home, String jobId) {
        return new GitCommand(
                home.toAbsolutePath().normalize(),
                Optional.of(intakePath(home, jobId)),
                Set.of(),
                Optional.empty(),
                Optional.empty(),
                DEFAULT_TIMEOUT,
                ProcessSpec.DEFAULT_MAX_OUTPUT_BYTES,
                List.of(),
                Optional.empty(),
                Map.of());
    }

    /**
     * Commands on the repository of a workspace that the daemon has just created and that no container has started on
     * yet: {@code worktrees/<job_id>/.git} with the work tree {@code worktrees/<job_id>}. This is the one place where
     * git runs inside the area that later belongs to the agent, and it is sound only because provisioning deletes any
     * leftover first and creates the directory itself, so nothing the agent could have written exists. Never use it
     * after the container has started.
     */
    public static GitCommand forFreshWorkspace(Path home, String jobId) {
        Path absolute = home.toAbsolutePath().normalize();
        if (!Ulid.isValid(jobId)) {
            throw new IllegalArgumentException("not a job id");
        }
        Path workTree = absolute.resolve(WORKTREES_DIR).resolve(jobId);
        return new GitCommand(
                absolute,
                Optional.of(workTree.resolve(".git")),
                Set.of(),
                Optional.empty(),
                Optional.empty(),
                DEFAULT_TIMEOUT,
                ProcessSpec.DEFAULT_MAX_OUTPUT_BYTES,
                List.of(),
                Optional.of(workTree),
                Map.of());
    }

    /**
     * Commands that name no repository ({@code git --version}, {@code git init --bare <path>}). The working
     * directory is {@code $JCHAOS_HOME}.
     */
    public static GitCommand withoutRepository(Path home) {
        return new GitCommand(
                home.toAbsolutePath().normalize(),
                Optional.empty(),
                Set.of(),
                Optional.empty(),
                Optional.empty(),
                DEFAULT_TIMEOUT,
                ProcessSpec.DEFAULT_MAX_OUTPUT_BYTES,
                List.of(),
                Optional.empty(),
                Map.of());
    }

    /** {@code $JCHAOS_HOME/intake/<job_id>.git}; the job id must be a ULID, so it cannot name another directory. */
    public static Path intakePath(Path home, String jobId) {
        if (!Ulid.isValid(jobId)) {
            throw new IllegalArgumentException("not a job id");
        }
        return home.toAbsolutePath().normalize().resolve(INTAKE_DIR).resolve(jobId + ".git");
    }

    /** The mirror directory of {@code home}. */
    public static Path mirrorPath(Path home) {
        return home.toAbsolutePath().normalize().resolve(MIRROR_DIR);
    }

    public GitCommand allowing(Protocol... more) {
        Set<Protocol> all = EnumSet.noneOf(Protocol.class);
        all.addAll(protocols);
        all.addAll(List.of(more));
        return new GitCommand(home, gitDir, all, originToken, identity, timeout, maxOutputBytes, extraConfig, workTree, extraEnv);
    }

    /**
     * Sends the GitHub token to {@code github.com} over HTTPS with this command (and nowhere else): an
     * {@code Authorization} header set through {@code GIT_CONFIG_*}. Only the commands that talk to {@code origin}
     * call this.
     */
    public GitCommand withOriginToken(String token) {
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException("token must not be blank");
        }
        return new GitCommand(home, gitDir, protocols, Optional.of(token), identity, timeout, maxOutputBytes, extraConfig, workTree, extraEnv);
    }

    /** Sets the {@code GIT_AUTHOR_*} and {@code GIT_COMMITTER_*} variables to {@link GitIdentity#DEFAULT}. */
    public GitCommand asDaemon() {
        return asDaemon(GitIdentity.DEFAULT);
    }

    /** Sets the {@code GIT_AUTHOR_*} and {@code GIT_COMMITTER_*} variables to {@code as}. */
    public GitCommand asDaemon(GitIdentity as) {
        return new GitCommand(home, gitDir, protocols, originToken, Optional.of(as), timeout, maxOutputBytes, extraConfig, workTree, extraEnv);
    }

    public GitCommand timeout(Duration value) {
        return new GitCommand(home, gitDir, protocols, originToken, identity, value, maxOutputBytes, extraConfig, workTree, extraEnv);
    }

    public GitCommand maxOutputBytes(int value) {
        return new GitCommand(home, gitDir, protocols, originToken, identity, timeout, value, extraConfig, workTree, extraEnv);
    }

    /**
     * Adds one {@code -c key=value} setting for this command, for example {@code fetch.fsckObjects=true}. The key and
     * value are fixed by the caller, never taken from an agent.
     */
    public GitCommand withConfig(String setting) {
        List<String> all = new ArrayList<>(extraConfig);
        all.add(setting);
        return new GitCommand(home, gitDir, protocols, originToken, identity, timeout, maxOutputBytes, all, workTree, extraEnv);
    }

    /** Sets one environment variable for this command, for example {@code GIT_INDEX_FILE} (a path the daemon made). */
    public GitCommand withEnv(String name, String value) {
        Map<String, String> all = new LinkedHashMap<>(extraEnv);
        all.put(name, value);
        return new GitCommand(home, gitDir, protocols, originToken, identity, timeout, maxOutputBytes, extraConfig, workTree, all);
    }

    public Optional<Path> gitDir() {
        return gitDir;
    }

    /** The {@link ProcessSpec} of {@code git <hardening> [--git-dir=<dir>] <args>}. */
    public ProcessSpec spec(String... args) {
        return spec(List.of(args));
    }

    public ProcessSpec spec(List<String> args) {
        if (args.isEmpty() || args.get(0).startsWith("-")) {
            throw new IllegalArgumentException("the first argument must be a git subcommand");
        }
        List<String> command = new ArrayList<>();
        command.add("git");
        command.add("--no-optional-locks");
        for (String setting : hardening()) {
            command.add("-c");
            command.add(setting);
        }
        gitDir.ifPresent(dir -> command.add("--git-dir=" + dir));
        workTree.ifPresent(dir -> command.add("--work-tree=" + dir));
        command.addAll(args);

        ProcessSpec spec = new ProcessSpec(
                command,
                Optional.of(home),
                environment(),
                Set.of(),
                Optional.empty(),
                timeout,
                maxOutputBytes);
        if (originToken.isPresent()) {
            spec = spec.withEnv("GIT_CONFIG_COUNT", "1")
                    .withEnv("GIT_CONFIG_KEY_0", "http.https://github.com/.extraheader")
                    .withSecretEnv(TOKEN_VALUE, authorizationHeader(originToken.get()));
        }
        return spec;
    }

    /** The {@code -c key=value} settings, in order: the fixed ones, then the enabled transports. */
    List<String> hardening() {
        List<String> settings = new ArrayList<>(List.of(
                "core.hooksPath=/dev/null",
                "core.fsmonitor=false",
                "core.pager=cat",
                "credential.helper=",
                "gc.auto=0",
                "maintenance.auto=false",
                "protocol.allow=never"));
        for (Protocol protocol : protocols) {
            settings.add("protocol." + protocol.key + ".allow=always");
        }
        settings.addAll(extraConfig);
        return settings;
    }

    private Map<String, String> environment() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("GIT_CONFIG_GLOBAL", "/dev/null");
        env.put("GIT_CONFIG_NOSYSTEM", "1");
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GIT_PAGER", "cat");
        env.put("PAGER", "cat");
        env.put("GIT_OPTIONAL_LOCKS", "0");
        env.putAll(extraEnv);
        identity.ifPresent(who -> {
            env.put("GIT_AUTHOR_NAME", who.name());
            env.put("GIT_AUTHOR_EMAIL", who.email());
            env.put("GIT_COMMITTER_NAME", who.name());
            env.put("GIT_COMMITTER_EMAIL", who.email());
        });
        return env;
    }

    private static String authorizationHeader(String token) {
        String credentials = "x-access-token:" + token;
        return "AUTHORIZATION: basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Rejects a value that git would read as an option or that cannot be one argument: ref names, shas and paths that
     * come from outside the daemon go through here before they reach a command line.
     */
    public static String requireArgument(String value) {
        if (value == null || value.isEmpty() || value.startsWith("-") || value.indexOf('\0') >= 0
                || value.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("not a safe git argument");
        }
        return value;
    }
}
