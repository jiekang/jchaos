package jchaos.ops;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import jchaos.config.JchaosConfig;
import jchaos.fakes.MutableClock;
import jchaos.fakes.RecordingPodman;
import jchaos.fakes.TestConfig;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.Ulid;
import jchaos.release.ReleaseOrchestrator;
import jchaos.scan.DailyScheduler;
import jchaos.store.CandidatePatch;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.JobPatch;
import jchaos.store.NewCandidate;
import jchaos.store.NewJob;
import jchaos.store.SqliteStateStore;
import jchaos.store.SyncKeys;
import jchaos.supervisor.ContainerSupervisor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** WP3.3: the operator command consumer of architecture 14.4 on a real store and real files. */
class CommandConsumerTest {

    private static final Instant T0 = Instant.parse("2026-03-01T10:00:00Z");
    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
    private static final String BUG = "JDK-8212345";
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path home;

    MutableClock clock;
    SqliteStateStore store;
    RecordingPodman podman;
    Scanner scanner;
    Guard guard;
    Releases releases;
    CommandConsumer consumer;
    Ulid ulid;

    static final class Releases extends ReleaseOrchestrator {
        final List<String> calls = new ArrayList<>();
        boolean fail;
        String error;

        Releases() {
            super(null, null, null, null, null, null);
        }

        @Override
        public boolean handleReleaseVerifyCommand(String tag, String branch, StringBuilder errorOut) {
            calls.add(tag + " " + branch);
            if (fail) {
                throw new IllegalStateException("the mirror is down");
            }
            if (error != null) {
                errorOut.append(error);
                return false;
            }
            return true;
        }
    }

    static final class Scanner extends DailyScheduler {
        int calls;
        boolean fail;

        @Override
        public synchronized void scanNow() {
            calls++;
            if (fail) {
                throw new IllegalStateException("the mirror is down");
            }
        }
    }

    static final class Guard extends DiskGuard {
        int calls;
        boolean fail;

        Guard(SqliteStateStore store) {
            super(store, null);
        }

        @Override
        public void collect() {
            calls++;
            if (fail) {
                throw new IllegalStateException("the disk is gone");
            }
        }
    }

    @BeforeEach
    void setUp() {
        clock = new MutableClock(T0);
        ulid = new Ulid(clock);
        JchaosConfig config = TestConfig.of(home);
        store = SqliteStateStore.open(home.resolve("state.db"), clock);
        podman = new RecordingPodman();
        scanner = new Scanner();
        guard = new Guard(store);
        releases = new Releases();
        consumer = new CommandConsumer(store, config, clock, podman.client(), scanner, guard, releases);
    }

    @AfterEach
    void close() {
        store.close();
    }

    // ---- helpers

    private Path commands() {
        return CommandFiles.commandsDirectory(home);
    }

    private Path rejected() {
        return CommandFiles.rejectedDirectory(home);
    }

    /** Writes a command file like {@code jchaosctl} does and returns its id. */
    private String send(OperatorCommand.Name name, Map<String, String> args) throws IOException {
        clock.advance(Duration.ofSeconds(1));
        return CommandFiles.write(home, clock, name, args);
    }

    private String send(OperatorCommand.Name name) throws IOException {
        return send(name, Map.of());
    }

    private Path put(String fileName, String content) throws IOException {
        Files.createDirectories(commands());
        Path file = commands().resolve(fileName);
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    private static String document(String id, String command, String args) {
        return OperatorCommandTest.json(OperatorCommand.SCHEMA, id, OperatorCommandTest.TS, command, args);
    }

    private List<String> pendingFiles() throws IOException {
        if (!Files.isDirectory(commands())) {
            return List.of();
        }
        try (Stream<Path> listing = Files.list(commands())) {
            return listing.filter(Files::isRegularFile)
                    .map(path -> path.getFileName().toString())
                    .sorted()
                    .toList();
        }
    }

    private List<String> rejectedFiles() throws IOException {
        if (!Files.isDirectory(rejected())) {
            return List.of();
        }
        try (Stream<Path> listing = Files.list(rejected())) {
            return listing.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    private List<Event> events(String type) {
        return store.eventsByType(type, 0, 100);
    }

    private static JsonNode detail(Event event) {
        try {
            return JSON.readTree(event.detailJson().orElseThrow());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void candidate(String bug, CandidateStatus status) {
        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate(bug, "title", SHA));
            CandidatePatch patch = CandidatePatch.status(status);
            if (status == CandidateStatus.PR_OPEN) {
                patch.setPrNumber(77);
            }
            writer.updateCandidate(bug, Optional.empty(), patch);
        });
    }

    private String job(String bug, JobKind kind) {
        String id = ulid.next();
        store.run(Durability.NORMAL, writer -> writer.insertJob(new NewJob(id, bug, kind, "fp-" + id)));
        return id;
    }

    private void run(String jobId) {
        store.run(Durability.FULL, writer -> writer.transitionJob(
                jobId,
                JobState.QUEUED,
                JobPatch.to(JobState.RUNNING).setStartedAt(clock.instant()).setContainerId("c-" + jobId)));
    }

    // ---- nothing to do

    @Test
    void withoutACommandsDirectoryNothingHappens() {
        assertThat(consumer.processPending()).isZero();
        assertThat(commands()).doesNotExist();
    }

    @Test
    void anEmptyDirectoryDoesNothing() throws IOException {
        Files.createDirectories(commands());

        assertThat(consumer.processPending()).isZero();
        assertThat(events(EventTypes.COMMAND_APPLIED)).isEmpty();
    }

    // ---- pause and resume

    @Test
    void pauseSetsTheKeyWritesTheEventsAndDeletesTheFile() throws IOException {
        String id = send(OperatorCommand.Name.PAUSE);

        assertThat(consumer.processPending()).isEqualTo(1);

        assertThat(store.syncState(SyncKeys.DISPATCH_PAUSED)).contains("true");
        assertThat(events(EventTypes.PAUSED)).hasSize(1);
        assertThat(detail(events(EventTypes.PAUSED).get(0)).get("source").asText()).isEqualTo("command");
        List<Event> applied = events(EventTypes.COMMAND_APPLIED);
        assertThat(applied).hasSize(1);
        assertThat(detail(applied.get(0)).get("id").asText()).isEqualTo(id);
        assertThat(detail(applied.get(0)).get("command").asText()).isEqualTo("pause");
        assertThat(store.commandApplied(id)).isTrue();
        assertThat(pendingFiles()).isEmpty();
    }

    @Test
    void resumeClearsThePauseAndThePausedUntil() throws IOException {
        send(OperatorCommand.Name.PAUSE);
        store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.DISPATCH_PAUSED_UNTIL, T0.plusSeconds(3600).toString()));
        consumer.processPending();

        String id = send(OperatorCommand.Name.RESUME);
        assertThat(consumer.processPending()).isEqualTo(1);

        assertThat(store.syncState(SyncKeys.DISPATCH_PAUSED)).contains("false");
        assertThat(store.syncState(SyncKeys.DISPATCH_PAUSED_UNTIL)).isEmpty();
        assertThat(events(EventTypes.RESUMED)).hasSize(1);
        assertThat(detail(events(EventTypes.RESUMED).get(0)).get("source").asText()).isEqualTo("command");
        assertThat(store.commandApplied(id)).isTrue();
        assertThat(pendingFiles()).isEmpty();
    }

    // ---- idempotency

    @Test
    void aReplayedCommandIsDeletedWithoutBeingAppliedAgain() throws IOException {
        String id = send(OperatorCommand.Name.PAUSE);
        Path file = commands().resolve(pendingFiles().get(0));
        String content = Files.readString(file);
        consumer.processPending();
        // Someone resumed by other means; a crash left the file of the applied command behind.
        store.run(Durability.NORMAL, writer -> writer.putSyncState(SyncKeys.DISPATCH_PAUSED, "false"));
        put(file.getFileName().toString(), content);

        assertThat(consumer.processPending()).isEqualTo(1);

        assertThat(store.syncState(SyncKeys.DISPATCH_PAUSED)).contains("false");
        assertThat(events(EventTypes.PAUSED)).hasSize(1);
        assertThat(events(EventTypes.COMMAND_APPLIED)).hasSize(1);
        assertThat(events(EventTypes.COMMAND_REJECTED)).isEmpty();
        assertThat(store.commandApplied(id)).isTrue();
        assertThat(pendingFiles()).isEmpty();
    }

    @Test
    void aRejectedCommandIsNotRecordedAsApplied() throws IOException {
        String id = send(OperatorCommand.Name.CANCEL, Map.of("bug_id", BUG));
        consumer.processPending();
        assertThat(events(EventTypes.COMMAND_REJECTED)).hasSize(1);
        assertThat(store.commandApplied(id)).isFalse();
    }

    // ---- rejection

    @Test
    void invalidFilesAreMovedToRejectedWithAnEvent() throws IOException {
        Map<String, String> files = new java.util.LinkedHashMap<>();
        files.put("1-not-json.json", "this is not json");
        files.put("2-array.json", "[]");
        files.put("3-schema.json", OperatorCommandTest.json("jchaos.command.v9", OperatorCommandTest.ID, OperatorCommandTest.TS, "pause", "{}"));
        files.put("4-unknown.json", OperatorCommandTest.json("reboot", "{}"));
        files.put("5-bad-id.json", OperatorCommandTest.json(OperatorCommand.SCHEMA, "123", OperatorCommandTest.TS, "pause", "{}"));
        files.put("6-pause-args.json", OperatorCommandTest.json("pause", "{\"x\":\"y\"}"));
        files.put("7-cancel-bare.json", OperatorCommandTest.json("cancel", "{}"));
        files.put("8-cancel-bad.json", OperatorCommandTest.json("cancel", "{\"bug_id\":\"../etc\"}"));
        for (Map.Entry<String, String> file : files.entrySet()) {
            put(file.getKey(), file.getValue());
        }

        assertThat(consumer.processPending()).isEqualTo(files.size());

        assertThat(pendingFiles()).isEmpty();
        assertThat(rejectedFiles()).containsExactlyElementsOf(files.keySet());
        assertThat(events(EventTypes.COMMAND_REJECTED)).hasSize(files.size());
        assertThat(events(EventTypes.COMMAND_APPLIED)).isEmpty();
        assertThat(store.syncState(SyncKeys.DISPATCH_PAUSED)).isEmpty();
    }

    @Test
    void theRejectedEventNamesTheIdTheCommandAndTheReason() throws IOException {
        put("1-reboot.json", OperatorCommandTest.json("reboot", "{}"));
        put("2-garbage.json", "{");

        consumer.processPending();

        List<Event> rejected = events(EventTypes.COMMAND_REJECTED);
        JsonNode first = detail(rejected.get(0));
        assertThat(first.get("id").asText()).isEqualTo(OperatorCommandTest.ID);
        assertThat(first.get("command").asText()).isEqualTo("reboot");
        assertThat(first.get("reason").asText()).isEqualTo("unknown command");
        JsonNode second = detail(rejected.get(1));
        assertThat(second.has("id")).isFalse();
        assertThat(second.has("command")).isFalse();
        assertThat(second.get("reason").asText()).isEqualTo("not valid JSON");
    }

    @Test
    void theRejectedDirectoryIsPrivate() throws IOException {
        put("1-garbage.json", "{");

        consumer.processPending();

        assertThat(Files.getPosixFilePermissions(rejected()))
                .containsExactlyInAnyOrder(
                        java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                        java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                        java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE);
    }

    @Test
    void aFileThatIsNotUtf8IsRejected() throws IOException {
        Files.createDirectories(commands());
        Files.write(commands().resolve("1-binary.json"), new byte[] {(byte) 0xff, (byte) 0xfe, 0x7b, (byte) 0x80});

        consumer.processPending();

        assertThat(rejectedFiles()).containsExactly("1-binary.json");
        assertThat(detail(events(EventTypes.COMMAND_REJECTED).get(0)).get("reason").asText())
                .isEqualTo("not valid UTF-8");
    }

    @Test
    void anOversizeFileIsRejectedWithoutBeingRead() throws IOException {
        put("1-huge.json", " ".repeat((int) CommandConsumer.MAX_FILE_BYTES + 1));

        consumer.processPending();

        assertThat(rejectedFiles()).containsExactly("1-huge.json");
        assertThat(detail(events(EventTypes.COMMAND_REJECTED).get(0)).get("reason").asText())
                .isEqualTo("file is too large");
    }

    @Test
    void aBadFileDoesNotBlockTheGoodOnesAfterIt() throws IOException {
        put("1-garbage.json", "{");
        String id = send(OperatorCommand.Name.PAUSE);

        assertThat(consumer.processPending()).isEqualTo(2);

        assertThat(store.commandApplied(id)).isTrue();
        assertThat(rejectedFiles()).containsExactly("1-garbage.json");
    }

    // ---- which files are looked at

    @Test
    void temporaryFilesAreLeftAlone() throws IOException {
        String content = OperatorCommandTest.json("pause", "{}");
        Path temporary = put("1-0000.json.tmp", content);

        assertThat(consumer.processPending()).isZero();

        assertThat(temporary).exists();
        assertThat(store.syncState(SyncKeys.DISPATCH_PAUSED)).isEmpty();
        assertThat(events(EventTypes.COMMAND_APPLIED)).isEmpty();
        assertThat(events(EventTypes.COMMAND_REJECTED)).isEmpty();
    }

    @Test
    void otherNamesAndDirectoriesAreLeftAlone() throws IOException {
        put("notes.txt", "pause");
        Files.createDirectories(commands().resolve("sub.json"));

        assertThat(consumer.processPending()).isZero();

        assertThat(commands().resolve("notes.txt")).exists();
        assertThat(commands().resolve("sub.json")).isDirectory();
        assertThat(events(EventTypes.COMMAND_REJECTED)).isEmpty();
    }

    @Test
    void aSymbolicLinkIsNeverFollowed() throws IOException {
        Path outside = home.resolve("outside.json");
        Files.writeString(outside, OperatorCommandTest.json("pause", "{}"));
        Files.createDirectories(commands());
        Files.createSymbolicLink(commands().resolve("1-link.json"), outside);

        assertThat(consumer.processPending()).isZero();

        assertThat(Files.isSymbolicLink(commands().resolve("1-link.json"))).isTrue();
        assertThat(outside).exists();
        assertThat(store.syncState(SyncKeys.DISPATCH_PAUSED)).isEmpty();
    }

    @Test
    void filesAreProcessedInNameOrder() throws IOException {
        String first = "01HZX3K9M2Q7R8S5T6V4W1Y0AB";
        String second = "01HZX3K9M2Q7R8S5T6V4W1Y0AC";
        String third = "01HZX3K9M2Q7R8S5T6V4W1Y0AD";
        // Written in the reverse order of their names.
        put("3-c.json", document(third, "pause", "{}"));
        put("1-a.json", document(first, "pause", "{}"));
        put("2-b.json", document(second, "resume", "{}"));

        assertThat(consumer.processPending()).isEqualTo(3);

        assertThat(events(EventTypes.COMMAND_APPLIED).stream().map(e -> detail(e).get("id").asText()))
                .containsExactly(first, second, third);
        assertThat(store.syncState(SyncKeys.DISPATCH_PAUSED)).contains("true");
    }

    // ---- cancel

    @Test
    void cancelEndsTheJobsAndFailsACandidateWithoutAPr() throws IOException {
        candidate(BUG, CandidateStatus.AUTHORING);
        String author = job(BUG, JobKind.AUTHOR);
        run(author);
        String review = job(BUG, JobKind.REVIEW);
        String id = send(OperatorCommand.Name.CANCEL, Map.of("bug_id", BUG));

        assertThat(consumer.processPending()).isEqualTo(1);

        assertThat(store.job(author).orElseThrow().state()).isEqualTo(JobState.CANCELLED);
        assertThat(store.job(review).orElseThrow().state()).isEqualTo(JobState.CANCELLED);
        assertThat(store.job(author).orElseThrow().finishedAt()).contains(clock.instant());
        assertThat(store.job(author).orElseThrow().containerId()).isEmpty();
        var candidate = store.candidate(BUG).orElseThrow();
        assertThat(candidate.status()).isEqualTo(CandidateStatus.FAILED);
        assertThat(candidate.failureReason()).contains("CANCELLED");

        assertThat(events(EventTypes.JOB_CANCELLED)).hasSize(2);
        List<Event> changed = events(EventTypes.STATUS_CHANGED);
        assertThat(changed).hasSize(1);
        assertThat(detail(changed.get(0)).get("from").asText()).isEqualTo("authoring");
        assertThat(detail(changed.get(0)).get("to").asText()).isEqualTo("failed");
        List<Event> applied = events(EventTypes.COMMAND_APPLIED);
        assertThat(applied).hasSize(1);
        assertThat(applied.get(0).bugId()).contains(BUG);
        assertThat(detail(applied.get(0)).get("id").asText()).isEqualTo(id);
        assertThat(pendingFiles()).isEmpty();
    }

    @Test
    void cancelStopsTheContainerOfARunningJobOnly() throws IOException {
        candidate(BUG, CandidateStatus.AUTHORING);
        String author = job(BUG, JobKind.AUTHOR);
        run(author);
        job(BUG, JobKind.REVIEW);
        send(OperatorCommand.Name.CANCEL, Map.of("bug_id", BUG));

        consumer.processPending();

        String name = ContainerSupervisor.containerName(author);
        assertThat(podman.calls).containsExactly("kill " + name, "remove " + name);
    }

    @Test
    void cancelClosesACandidateThatHasAPr() throws IOException {
        candidate(BUG, CandidateStatus.PR_OPEN);
        String review = job(BUG, JobKind.REVIEW);
        send(OperatorCommand.Name.CANCEL, Map.of("bug_id", BUG));

        consumer.processPending();

        assertThat(store.job(review).orElseThrow().state()).isEqualTo(JobState.CANCELLED);
        var candidate = store.candidate(BUG).orElseThrow();
        assertThat(candidate.status()).isEqualTo(CandidateStatus.CLOSED);
        assertThat(candidate.failureReason()).isEmpty();
        assertThat(podman.calls).isEmpty();
    }

    @Test
    void cancelLeavesFinishedJobsAndTerminalCandidatesAlone() throws IOException {
        candidate(BUG, CandidateStatus.MERGED);
        String done = job(BUG, JobKind.AUTHOR);
        run(done);
        store.run(Durability.FULL, writer -> writer.transitionJob(
                done, JobState.RUNNING, JobPatch.to(JobState.SUCCEEDED).setFinishedAt(clock.instant())));
        String id = send(OperatorCommand.Name.CANCEL, Map.of("bug_id", BUG));

        consumer.processPending();

        assertThat(store.job(done).orElseThrow().state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(store.candidate(BUG).orElseThrow().status()).isEqualTo(CandidateStatus.MERGED);
        assertThat(events(EventTypes.JOB_CANCELLED)).isEmpty();
        assertThat(events(EventTypes.STATUS_CHANGED)).isEmpty();
        assertThat(store.commandApplied(id)).isTrue();
    }

    @Test
    void cancelOnlyTouchesTheNamedBug() throws IOException {
        candidate(BUG, CandidateStatus.QUEUED);
        candidate("JDK-8999999", CandidateStatus.QUEUED);
        job(BUG, JobKind.TRIAGE);
        String other = job("JDK-8999999", JobKind.TRIAGE);
        send(OperatorCommand.Name.CANCEL, Map.of("bug_id", BUG));

        consumer.processPending();

        assertThat(store.job(other).orElseThrow().state()).isEqualTo(JobState.QUEUED);
        assertThat(store.candidate("JDK-8999999").orElseThrow().status()).isEqualTo(CandidateStatus.QUEUED);
    }

    @Test
    void cancelOfAnUnknownBugIsRejected() throws IOException {
        String id = send(OperatorCommand.Name.CANCEL, Map.of("bug_id", BUG));

        consumer.processPending();

        assertThat(store.commandApplied(id)).isFalse();
        assertThat(rejectedFiles()).hasSize(1);
        assertThat(detail(events(EventTypes.COMMAND_REJECTED).get(0)).get("reason").asText())
                .isEqualTo("unknown candidate " + BUG);
    }

    // ---- scan-now and gc

    @Test
    void scanNowRunsTheScanAndRecordsTheCommand() throws IOException {
        String id = send(OperatorCommand.Name.SCAN_NOW);

        consumer.processPending();

        assertThat(scanner.calls).isEqualTo(1);
        assertThat(store.commandApplied(id)).isTrue();
        assertThat(pendingFiles()).isEmpty();
    }

    @Test
    void aFailedScanRejectsTheCommand() throws IOException {
        scanner.fail = true;
        String id = send(OperatorCommand.Name.SCAN_NOW);

        consumer.processPending();

        assertThat(store.commandApplied(id)).isFalse();
        assertThat(rejectedFiles()).hasSize(1);
        assertThat(detail(events(EventTypes.COMMAND_REJECTED).get(0)).get("reason").asText())
                .isEqualTo("the scan failed: IllegalStateException");
    }

    @Test
    void gcRunsTheDiskGuardAndRecordsTheCommand() throws IOException {
        String id = send(OperatorCommand.Name.GC);

        consumer.processPending();

        assertThat(guard.calls).isEqualTo(1);
        assertThat(store.commandApplied(id)).isTrue();
        assertThat(pendingFiles()).isEmpty();
    }

    @Test
    void aFailedCollectionRejectsTheCommand() throws IOException {
        guard.fail = true;
        String id = send(OperatorCommand.Name.GC);

        consumer.processPending();

        assertThat(store.commandApplied(id)).isFalse();
        assertThat(detail(events(EventTypes.COMMAND_REJECTED).get(0)).get("reason").asText())
                .isEqualTo("the collection failed: IllegalStateException");
    }

    // ---- release-verify

    @Test
    void releaseVerifyHandsTheTagAndTheBranchToTheOrchestratorAndRecordsTheCommand() throws IOException {
        String id = send(OperatorCommand.Name.RELEASE_VERIFY, Map.of("tag", "jdk-11.0.30", "branch", "release/jdk-11.0.30-fix"));

        consumer.processPending();

        assertThat(releases.calls).containsExactly("jdk-11.0.30 release/jdk-11.0.30-fix");
        assertThat(store.commandApplied(id)).isTrue();
        assertThat(pendingFiles()).isEmpty();
        assertThat(rejectedFiles()).isEmpty();
    }

    @Test
    void releaseVerifyTheOrchestratorRefusesIsRejectedWithItsReason() throws IOException {
        releases.error = "Release jdk-11.0.30 is not in verification_failed state";
        String id = send(OperatorCommand.Name.RELEASE_VERIFY, Map.of("tag", "jdk-11.0.30", "branch", "release/jdk-11.0.30-fix"));

        consumer.processPending();

        assertThat(store.commandApplied(id)).isFalse();
        assertThat(rejectedFiles()).hasSize(1);
        assertThat(detail(events(EventTypes.COMMAND_REJECTED).get(0)).get("reason").asText())
                .isEqualTo("Release jdk-11.0.30 is not in verification_failed state");
    }

    @Test
    void aFailingReleaseVerifyRejectsTheCommand() throws IOException {
        releases.fail = true;
        String id = send(OperatorCommand.Name.RELEASE_VERIFY, Map.of("tag", "jdk-11.0.30", "branch", "release/jdk-11.0.30-fix"));

        consumer.processPending();

        assertThat(store.commandApplied(id)).isFalse();
        assertThat(detail(events(EventTypes.COMMAND_REJECTED).get(0)).get("reason").asText())
                .isEqualTo("the release verification failed: IllegalStateException");
    }

    // ---- what the events never hold

    @Test
    void noEventHoldsTheContentOfARejectedFile() throws IOException {
        String secret = "ghp_0123456789abcdefghijklmnopqrstuvwxyz";
        put("1-secret.json", OperatorCommandTest.json("cancel", "{\"bug_id\":\"" + secret + "\"}"));
        put("2-secret.json", "{\"token\":\"" + secret + "\"");

        consumer.processPending();

        List<String> all = new ArrayList<>();
        events(EventTypes.COMMAND_REJECTED).forEach(event -> all.add(event.detailJson().orElseThrow()));
        assertThat(all).hasSize(2).noneMatch(text -> text.contains(secret));
    }
}
