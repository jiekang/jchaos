package jchaos.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;
import jchaos.config.PrivateFiles;
import jchaos.fakes.MutableClock;
import jchaos.fakes.TestConfig;
import jchaos.ops.CommandFiles;
import jchaos.ops.OperatorCommand;
import jchaos.ops.OperatorCommand.Name;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

/** WP3.3: the {@code jchaosctl} write commands, with real files and the real atomic write. */
class WriteCommandsTest {

    private static final Instant T0 = Instant.parse("2026-03-01T10:00:00Z");

    @TempDir
    Path home;

    MutableClock clock;
    StringWriter out;
    StringWriter err;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(T0);
        out = new StringWriter();
        err = new StringWriter();
    }

    private int run(WriteCommand command, String... args) {
        command.config = TestConfig.of(home);
        command.clock = clock;
        CommandLine line = new CommandLine(command);
        line.setOut(new PrintWriter(out, true));
        line.setErr(new PrintWriter(err, true));
        return line.execute(args);
    }

    private List<Path> files() throws IOException {
        Path directory = CommandFiles.commandsDirectory(home);
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        try (Stream<Path> listing = Files.list(directory)) {
            return listing.sorted().toList();
        }
    }

    private OperatorCommand onlyCommand() throws IOException {
        List<Path> files = files();
        assertThat(files).hasSize(1);
        Path file = files.get(0);
        assertThat(file.getFileName().toString()).endsWith(".json").doesNotContain(".tmp");
        OperatorCommand.Parsed parsed = OperatorCommand.parse(Files.readString(file));
        assertThat(parsed).isInstanceOf(OperatorCommand.Valid.class);
        return ((OperatorCommand.Valid) parsed).command();
    }

    // ---- pause and resume

    @Test
    void pauseCreatesThePauseFileAndQueuesTheCommand() throws IOException {
        assertThat(run(new PauseCommand())).isZero();

        assertThat(CommandFiles.pauseFile(home)).exists();
        assertThat(PrivateFiles.isPrivate(CommandFiles.pauseFile(home))).isTrue();
        OperatorCommand command = onlyCommand();
        assertThat(command.command()).isEqualTo(Name.PAUSE);
        assertThat(command.args()).isEmpty();
        assertThat(command.ts()).isEqualTo(T0);
        assertThat(out.toString()).isEqualTo("queued pause (" + command.id() + ")" + System.lineSeparator());
        assertThat(err.toString()).isEmpty();
    }

    @Test
    void pauseWorksWhenThePauseFileIsThereAlready() throws IOException {
        CommandFiles.createPauseFile(home);

        assertThat(run(new PauseCommand())).isZero();

        assertThat(CommandFiles.pauseFile(home)).exists();
        assertThat(onlyCommand().command()).isEqualTo(Name.PAUSE);
    }

    @Test
    void resumeRemovesThePauseFileAndQueuesTheCommand() throws IOException {
        CommandFiles.createPauseFile(home);

        assertThat(run(new ResumeCommand())).isZero();

        assertThat(CommandFiles.pauseFile(home)).doesNotExist();
        assertThat(onlyCommand().command()).isEqualTo(Name.RESUME);
        assertThat(out.toString()).startsWith("queued resume (");
    }

    @Test
    void resumeWithoutAPauseFileStillQueuesTheCommand() throws IOException {
        assertThat(run(new ResumeCommand())).isZero();

        assertThat(onlyCommand().command()).isEqualTo(Name.RESUME);
    }

    // ---- scan-now, gc, cancel

    @Test
    void scanNowQueuesTheCommand() throws IOException {
        assertThat(run(new ScanNowCommand())).isZero();

        assertThat(onlyCommand().command()).isEqualTo(Name.SCAN_NOW);
        assertThat(CommandFiles.pauseFile(home)).doesNotExist();
    }

    @Test
    void gcQueuesTheCommand() throws IOException {
        assertThat(run(new GcCommand())).isZero();

        assertThat(onlyCommand().command()).isEqualTo(Name.GC);
    }

    @Test
    void cancelQueuesTheCommandWithTheBugId() throws IOException {
        assertThat(run(new CancelCommand(), "JDK-8212345")).isZero();

        OperatorCommand command = onlyCommand();
        assertThat(command.command()).isEqualTo(Name.CANCEL);
        assertThat(command.args()).containsOnlyKeys("bug_id").containsEntry("bug_id", "JDK-8212345");
    }

    @Test
    void cancelRefusesAnythingThatIsNotABugId() throws IOException {
        for (String bug : List.of("8212345", "JDK-82", "jdk-8212345", "JDK-8212345/../x", "JDK-8212345 JDK-8212346")) {
            err.getBuffer().setLength(0);
            assertThat(run(new CancelCommand(), bug)).as(bug).isEqualTo(2);
            assertThat(err.toString()).contains("not a bug id");
        }

        assertThat(files()).isEmpty();
        assertThat(out.toString()).isEmpty();
    }

    @Test
    void cancelNeedsTheBugId() throws IOException {
        assertThat(run(new CancelCommand())).isEqualTo(2);

        assertThat(files()).isEmpty();
        assertThat(err.toString()).contains("<bug>");
    }

    // ---- release-verify

    @Test
    void releaseVerifyQueuesTheCommandWithTheTagAndTheBranch() throws IOException {
        assertThat(run(new ReleaseVerifyCommand(), "jdk-11.0.30", "release/jdk-11.0.30-fix")).isZero();

        OperatorCommand command = onlyCommand();
        assertThat(command.command()).isEqualTo(Name.RELEASE_VERIFY);
        assertThat(command.args())
                .containsOnlyKeys("tag", "branch")
                .containsEntry("tag", "jdk-11.0.30")
                .containsEntry("branch", "release/jdk-11.0.30-fix");
        assertThat(out.toString()).startsWith("queued release-verify (");
    }

    @Test
    void releaseVerifyRefusesABranchThatIsNotAReleaseBranch() throws IOException {
        assertThat(run(new ReleaseVerifyCommand(), "jdk-11.0.30", "master")).isEqualTo(2);

        assertThat(files()).isEmpty();
        assertThat(err.toString()).contains("not a release branch");
    }

    @Test
    void releaseVerifyNeedsTheTagAndTheBranch() throws IOException {
        assertThat(run(new ReleaseVerifyCommand(), "jdk-11.0.30")).isEqualTo(2);

        assertThat(files()).isEmpty();
        assertThat(err.toString()).contains("<branch>");
    }

    // ---- the files

    @Test
    void theCommandFileAndItsDirectoryArePrivateAndNoTemporaryFileIsLeft() throws IOException {
        run(new GcCommand());

        Path directory = CommandFiles.commandsDirectory(home);
        assertThat(PrivateFiles.isPrivate(directory)).isTrue();
        List<Path> files = files();
        assertThat(files).hasSize(1);
        assertThat(PrivateFiles.isPrivate(files.get(0))).isTrue();
        assertThat(files).noneMatch(file -> file.getFileName().toString().endsWith(".tmp"));
    }

    @Test
    void theFileNameStartsWithTheTimeSoNameOrderIsSendOrder() throws IOException {
        run(new PauseCommand());
        clock.advance(java.time.Duration.ofSeconds(1));
        run(new ResumeCommand());

        List<Path> files = files();
        assertThat(files).hasSize(2);
        assertThat(files.get(0).getFileName().toString()).startsWith(Long.toString(T0.toEpochMilli()) + "-");
        assertThat(OperatorCommand.parse(Files.readString(files.get(0))))
                .isInstanceOfSatisfying(OperatorCommand.Valid.class, valid -> assertThat(valid.command().command())
                        .isEqualTo(Name.PAUSE));
        assertThat(OperatorCommand.parse(Files.readString(files.get(1))))
                .isInstanceOfSatisfying(OperatorCommand.Valid.class, valid -> assertThat(valid.command().command())
                        .isEqualTo(Name.RESUME));
    }

    @Test
    void twoCommandsOfTheSameMillisecondGetDistinctFilesAndIds() throws IOException {
        run(new GcCommand());
        run(new GcCommand());

        assertThat(files()).hasSize(2);
        assertThat(out.toString().lines().distinct().count()).isEqualTo(2);
    }

    @Test
    void aCommandsPathThatIsAFileIsAnIoErrorWithoutDetail() throws IOException {
        Files.writeString(CommandFiles.commandsDirectory(home), "not a directory");

        assertThat(run(new ScanNowCommand())).isEqualTo(1);

        assertThat(err.toString()).startsWith("jchaosctl: cannot write the command: ");
        assertThat(err.toString()).doesNotContain(home.toString());
        assertThat(out.toString()).isEmpty();
    }
}
