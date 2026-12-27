package jchaos.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.jboss.logmanager.ExtLogRecord;
import org.junit.jupiter.api.Test;

class RedactingLogFilterTest {

    @Test
    void printfRecordsOfQuarkusAreFormattedThenRedacted() {
        ExtLogRecord record = new ExtLogRecord(Level.INFO, "started in %s mode, pushing to %s", ExtLogRecord.FormatStyle.PRINTF, "test");
        record.setParameters(new Object[] {"stage", "https://user:pa55word@github.com/o/r.git"});

        boolean loggable = new RedactingLogFilter().isLoggable(record);

        assertThat(loggable).isTrue();
        assertThat(record.getFormatStyle()).isEqualTo(ExtLogRecord.FormatStyle.NO_FORMAT);
        assertThat(record.getMessage()).isEqualTo("started in stage mode, pushing to https://***@github.com/o/r.git");
    }

    @Test
    void masksTokensInTheMessageAndInStringParametersAndNeverDropsTheRecord() {
        RedactingLogFilter filter = new RedactingLogFilter();
        LogRecord record = new LogRecord(Level.INFO, "push with ghp_0123456789abcdefABCDEF to {0} as {1}");
        record.setParameters(new Object[] {"https://user:pa55word@github.com/o/r.git", 42});

        boolean loggable = filter.isLoggable(record);

        assertThat(loggable).isTrue();
        assertThat(record.getMessage()).isEqualTo("push with *** to {0} as {1}");
        assertThat(record.getParameters()).containsExactly("https://***@github.com/o/r.git", 42);
    }

    @Test
    void aRecordWithoutParametersPasses() {
        LogRecord record = new LogRecord(Level.INFO, "plain message");

        assertThat(new RedactingLogFilter().isLoggable(record)).isTrue();
        assertThat(record.getMessage()).isEqualTo("plain message");
    }

    @Test
    void redactsMdcAndThrownExceptionMessages() {
        ExtLogRecord record = new ExtLogRecord(Level.SEVERE, "failed operation", ExtLogRecord.FormatStyle.NO_FORMAT, "test");
        record.putMdc("token", "ghp_0123456789abcdefABCDEF");
        record.putMdc("safe_key", "safe_val");
        record.setThrown(new RuntimeException("failed with token ghp_0123456789abcdefABCDEF in url"));

        boolean loggable = new RedactingLogFilter().isLoggable(record);

        assertThat(loggable).isTrue();
        assertThat(record.getMdc("token")).isEqualTo("***");
        assertThat(record.getMdc("safe_key")).isEqualTo("safe_val");
        assertThat(record.getThrown().getMessage()).isEqualTo("failed with token *** in url");
        assertThat(record.getThrown().toString()).contains("RuntimeException: failed with token *** in url");
    }
}
