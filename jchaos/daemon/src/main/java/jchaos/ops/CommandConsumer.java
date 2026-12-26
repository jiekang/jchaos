package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import jchaos.config.JchaosConfig;
import jchaos.config.PrivateFiles;
import jchaos.model.CandidateStatus;
import jchaos.model.JobState;
import jchaos.podman.PodmanClient;
import jchaos.release.ReleaseOrchestrator;
import jchaos.scan.DailyScheduler;
import jchaos.store.Candidate;
import jchaos.store.CandidatePatch;
import jchaos.store.Durability;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.JobPatch;
import jchaos.store.NewEvent;
import jchaos.store.StateStore;
import jchaos.store.SyncKeys;
import jchaos.supervisor.ContainerSupervisor;
import org.jboss.logging.Logger;

/**
 * Consumes the operator command files of {@code $JCHAOS_HOME/commands/} (architecture 14.4, 3.1). The dispatcher calls
 * {@link #processPending} at the start of every tick. The files are processed in name order, one at a time:
 *
 * <ol>
 *   <li>a file that does not satisfy the schema ({@link OperatorCommand#parse}) gets a {@code command_rejected} event
 *       and is moved to {@code commands/rejected/};
 *   <li>a file whose id was applied before ({@code StateReader.commandApplied}) is deleted without being applied again
 *       (a crash between the {@code command_applied} event and the delete leaves such a file);
 *   <li>any other is applied through the {@link StateStore} writer, its {@code command_applied} event is written in
 *       the same transaction as its effect (or right after it, for the commands whose effect is outside the
 *       database), and the file is deleted. A command that cannot be applied is rejected like an invalid one.
 * </ol>
 *
 * <p>Files that end in {@code .tmp} (still being written), directories and symbolic links are ignored. A file of more
 * than {@value #MAX_FILE_BYTES} bytes is rejected without being read.
 */
@ApplicationScoped
public class CommandConsumer {

    private static final Logger LOG = Logger.getLogger(CommandConsumer.class);

    static final long MAX_FILE_BYTES = 64 * 1024;
    private static final String SOURCE = "source";
    private static final String COMMAND_SOURCE = "command";

    private final StateStore store;
    private final JchaosConfig config;
    private final Clock clock;
    private final PodmanClient podman;
    private final DailyScheduler scanner;
    private final DiskGuard diskGuard;
    private final ReleaseOrchestrator releases;

    @Inject
    public CommandConsumer(
            StateStore store,
            JchaosConfig config,
            Clock clock,
            PodmanClient podman,
            DailyScheduler scanner,
            DiskGuard diskGuard,
            ReleaseOrchestrator releases) {
        this.store = store;
        this.config = config;
        this.clock = clock;
        this.podman = podman;
        this.scanner = scanner;
        this.diskGuard = diskGuard;
        this.releases = releases;
    }

    /**
     * Processes every command file that is there now. A failure with one file (an I/O error, a database error) is
     * logged with the exception class only and leaves the file for the next tick, and the other files still run.
     *
     * @return the number of files that were applied, deleted as already applied, or rejected
     */
    public synchronized int processPending() {
        Path directory = CommandFiles.commandsDirectory(config.home());
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return 0;
        }
        List<Path> files;
        try (Stream<Path> listing = Files.list(directory)) {
            files = listing.filter(path -> path.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            LOG.warnf("commands: cannot list the command directory: %s", e.getClass().getSimpleName());
            return 0;
        }
        LOG.debugf("commands: %d pending command file(s)", files.size());
        int handled = 0;
        for (Path file : files) {
            try {
                if (process(file)) {
                    handled++;
                }
            } catch (IOException | RuntimeException e) {
                LOG.warnf("commands: %s: %s", file.getFileName(), e.getClass().getSimpleName());
            }
        }
        return handled;
    }

    /** @return false if the file is not a regular file and was left alone */
    private boolean process(Path file) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile()) {
            return false;
        }
        if (attributes.size() > MAX_FILE_BYTES) {
            reject(file, Optional.empty(), Optional.empty(), "file is too large");
            return true;
        }
        String content;
        try {
            content = Files.readString(file, StandardCharsets.UTF_8);
        } catch (CharacterCodingException e) {
            reject(file, Optional.empty(), Optional.empty(), "not valid UTF-8");
            return true;
        }
        switch (OperatorCommand.parse(content)) {
            case OperatorCommand.Invalid invalid -> reject(file, invalid.id(), invalid.command(), invalid.reason());
            case OperatorCommand.Valid valid -> {
                OperatorCommand command = valid.command();
                if (store.commandApplied(command.id())) {
                    Files.deleteIfExists(file);
                    LOG.infof("commands: %s was applied before, file deleted", command.id());
                } else {
                    Optional<String> rejection = apply(command);
                    if (rejection.isPresent()) {
                        reject(file, Optional.of(command.id()), Optional.of(command.command().wire()), rejection.get());
                    } else {
                        Files.deleteIfExists(file);
                        LOG.infof("commands: %s applied (%s)", command.command().wire(), command.id());
                    }
                }
            }
        }
        return true;
    }

    // ---- the commands

    /** @return empty if the command was applied, otherwise the reason it cannot be */
    private Optional<String> apply(OperatorCommand command) {
        return switch (command.command()) {
            case PAUSE -> {
                store.run(Durability.NORMAL, writer -> {
                    writer.putSyncState(SyncKeys.DISPATCH_PAUSED, "true");
                    writer.appendEvent(NewEvent.of(EventTypes.PAUSED).with(SOURCE, COMMAND_SOURCE));
                    writer.appendEvent(applied(command));
                });
                yield Optional.empty();
            }
            case RESUME -> {
                store.run(Durability.NORMAL, writer -> {
                    writer.putSyncState(SyncKeys.DISPATCH_PAUSED, "false");
                    writer.removeSyncState(SyncKeys.DISPATCH_PAUSED_UNTIL);
                    writer.appendEvent(NewEvent.of(EventTypes.RESUMED).with(SOURCE, COMMAND_SOURCE));
                    writer.appendEvent(applied(command));
                });
                yield Optional.empty();
            }
            case CANCEL -> cancel(command);
            case SCAN_NOW -> {
                try {
                    scanner.scanNow();
                } catch (RuntimeException e) {
                    yield Optional.of("the scan failed: " + e.getClass().getSimpleName());
                }
                store.appendEvent(applied(command));
                yield Optional.empty();
            }
            case GC -> {
                try {
                    diskGuard.collect();
                } catch (RuntimeException e) {
                    yield Optional.of("the collection failed: " + e.getClass().getSimpleName());
                }
                store.appendEvent(applied(command));
                yield Optional.empty();
            }
            case RELEASE_VERIFY -> {
                StringBuilder error = new StringBuilder();
                boolean accepted;
                try {
                    accepted = releases.handleReleaseVerifyCommand(
                            command.args().get("tag"), command.args().get("branch"), error);
                } catch (RuntimeException e) {
                    yield Optional.of("the release verification failed: " + e.getClass().getSimpleName());
                }
                if (!accepted) {
                    yield Optional.of(error.toString());
                }
                store.appendEvent(applied(command));
                yield Optional.empty();
            }
        };
    }

    /**
     * Cancels every non-terminal job of the bug and ends the candidate: {@code closed} if it has a PR, otherwise
     * {@code failed} with the reason {@code CANCELLED}. Closing the PR and the issue on GitHub is the Gateway's business
     * and is done by the reconciliation of the terminal state (architecture 8.4), never here. The containers of the
     * cancelled running jobs are stopped after the transaction.
     */
    private Optional<String> cancel(OperatorCommand command) {
        String bugId = command.args().get("bug_id");
        if (store.candidate(bugId).isEmpty()) {
            return Optional.of("unknown candidate " + bugId);
        }
        LOG.debugf("commands: cancelling candidate %s", bugId);
        Instant now = clock.instant();
        List<String> containers = store.write(Durability.NORMAL, writer -> {
            List<String> running = new ArrayList<>();
            for (Job job : writer.jobsOf(bugId)) {
                if (!job.state().isActive()) {
                    continue;
                }
                JobPatch patch = JobPatch.to(JobState.CANCELLED)
                        .setFinishedAt(now)
                        .clearContainerId()
                        .clearLeaseUntil()
                        .clearNotBefore();
                if (writer.transitionJob(job.jobId(), job.state(), patch)) {
                    if (job.state() == JobState.RUNNING) {
                        running.add(ContainerSupervisor.containerName(job.jobId()));
                    }
                    writer.appendEvent(NewEvent.of(EventTypes.JOB_CANCELLED)
                            .bug(bugId)
                            .job(job.jobId())
                            .with("kind", job.kind().wire())
                            .with("attempt", job.attempt())
                            .with("reason", "cancelled by operator"));
                }
            }
            Candidate candidate = writer.candidate(bugId).orElseThrow();
            if (!candidate.status().isTerminal()) {
                CandidateStatus target = candidate.prNumber().isPresent() ? CandidateStatus.CLOSED : CandidateStatus.FAILED;
                CandidatePatch patch = CandidatePatch.status(target);
                if (target == CandidateStatus.FAILED) {
                    patch.setFailureReason("CANCELLED");
                }
                if (writer.updateCandidate(bugId, Optional.of(candidate.status()), patch)) {
                    writer.appendEvent(NewEvent.of(EventTypes.STATUS_CHANGED)
                            .bug(bugId)
                            .with("from", candidate.status().wire())
                            .with("to", target.wire())
                            .with("reason", "cancelled by operator"));
                }
            }
            writer.appendEvent(applied(command).bug(bugId));
            return running;
        });
        LOG.debugf("commands: candidate %s cancelled, stopping %d container(s)", bugId, containers.size());
        for (String name : containers) {
            try {
                podman.kill(name);
                podman.remove(name);
            } catch (RuntimeException e) {
                // The job is cancelled either way: a container that outlives it is removed by the recovery pass.
                LOG.warnf("commands: cannot stop container %s: %s", name, e.getClass().getSimpleName());
            }
        }
        return Optional.empty();
    }

    private static NewEvent applied(OperatorCommand command) {
        return NewEvent.of(EventTypes.COMMAND_APPLIED)
                .with("id", command.id())
                .with("command", command.command().wire());
    }

    // ---- rejection

    /** Writes the {@code command_rejected} event, then moves the file to {@code commands/rejected/}. */
    private void reject(Path file, Optional<String> id, Optional<String> command, String reason) throws IOException {
        NewEvent event = NewEvent.of(EventTypes.COMMAND_REJECTED);
        if (id.isPresent()) {
            event = event.with("id", id.get());
        }
        if (command.isPresent()) {
            event = event.with("command", command.get());
        }
        store.appendEvent(event.with("reason", reason).with("file", file.getFileName().toString()));

        Path rejected = CommandFiles.rejectedDirectory(config.home());
        PrivateFiles.createDirectories(rejected);
        Files.move(file, rejected.resolve(file.getFileName()), StandardCopyOption.REPLACE_EXISTING);
        LOG.warnf("commands: %s rejected: %s", file.getFileName(), reason);
    }
}
