package jchaos.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LogRetentionTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 27);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    @TempDir
    Path dir;

    private static String rotated(LocalDate day, int index) {
        return "jchaosd.log." + day.format(DAY) + "." + index;
    }

    private static LocalDate daysAgo(int days) {
        return TODAY.minusDays(days);
    }

    @Test
    void deletesRotatedFilesOlderThanTheRetentionKeepsTheBoundaryDay() throws IOException {
        Path old = write(rotated(daysAgo(LogRetention.RETENTION_DAYS + 1), 1));
        Path boundary = write(rotated(daysAgo(LogRetention.RETENTION_DAYS), 1));
        Path today = write(rotated(TODAY, 1));

        List<String> removed = LogRetention.prune(dir, TODAY);

        assertThat(removed).containsExactly(old.getFileName().toString());
        assertThat(old).doesNotExist();
        assertThat(boundary).exists();
        assertThat(today).exists();
    }

    @Test
    void deletesEveryIndexOfAnOldDay() throws IOException {
        LocalDate day = daysAgo(120);
        Path first = write(rotated(day, 1));
        Path second = write(rotated(day, 2));

        assertThat(LogRetention.prune(dir, TODAY)).containsExactlyInAnyOrder(
                first.getFileName().toString(), second.getFileName().toString());
    }

    @Test
    void leavesTheCurrentFileAndAnythingNotNamedLikeARotatedFileAlone() throws IOException {
        Path current = write("jchaosd.log");
        Path undated = write("jchaosd.log." + daysAgo(200).format(DAY));
        Path otherLog = write("other.log." + daysAgo(200).format(DAY) + ".1");
        Path invalidDate = write("jchaosd.log.2020-13-45.1");

        assertThat(LogRetention.prune(dir, TODAY)).isEmpty();
        assertThat(current).exists();
        assertThat(undated).exists();
        assertThat(otherLog).exists();
        assertThat(invalidDate).exists();
    }

    @Test
    void doesNotFollowSymbolicLinksOrDeleteTheirTargets() throws IOException {
        Path target = write("outside.txt");
        Path link = dir.resolve(rotated(daysAgo(200), 1));
        Files.createSymbolicLink(link, target);

        assertThat(LogRetention.prune(dir, TODAY)).isEmpty();
        assertThat(target).exists();
        assertThat(Files.isSymbolicLink(link)).isTrue();
    }

    @Test
    void aMissingDirectoryIsNotAnError() throws IOException {
        assertThat(LogRetention.prune(dir.resolve("absent"), TODAY)).isEmpty();
    }

    private Path write(String name) throws IOException {
        Path file = dir.resolve(name);
        Files.writeString(file, "log\n");
        return file;
    }
}
