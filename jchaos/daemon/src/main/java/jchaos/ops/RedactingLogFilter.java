package jchaos.ops;

import io.quarkus.logging.LoggingFilter;
import java.util.logging.Filter;
import java.util.logging.LogRecord;
import org.jboss.logmanager.ExtFormatter;
import org.jboss.logmanager.ExtLogRecord;

/**
 * The log filter of architecture 3.1.1 and 12: it masks the secrets of the environment, and the usual shapes of
 * tokens, in every log message and message parameter. Registered on the console and file handlers by name
 * ({@code quarkus.log.console.filter=redact}); it never drops a record.
 *
 * <p>Quarkus records are printf-style {@link ExtLogRecord}s. Their message is formatted first and the result is
 * redacted and stored as final text; replacing only the message would reset the format style and leave the
 * placeholders unexpanded.
 */
@LoggingFilter(name = "redact")
public final class RedactingLogFilter implements Filter {

    /** Applies the format style of a record (printf, message format or none) and nothing else. */
    private static final ExtFormatter MESSAGES = new ExtFormatter() {
        @Override
        public String format(ExtLogRecord record) {
            return formatMessage(record);
        }
    };

    private final SecretRedactor redactor = SecretRedactor.forEnvironment(System.getenv());

    @Override
    public boolean isLoggable(LogRecord record) {
        if (record instanceof ExtLogRecord ext) {
            String formatted = MESSAGES.formatMessage(ext);
            ext.setMessage(redactor.redact(formatted), ExtLogRecord.FormatStyle.NO_FORMAT);
            ext.setParameters(null);
            java.util.Map<String, String> mdc = ext.getMdcCopy();
            if (mdc != null && !mdc.isEmpty()) {
                for (java.util.Map.Entry<String, String> entry : mdc.entrySet()) {
                    if (entry.getValue() != null) {
                        ext.putMdc(entry.getKey(), redactor.redact(entry.getValue()));
                    }
                }
            }
            if (ext.getThrown() != null) {
                ext.setThrown(redactThrowable(ext.getThrown(), redactor));
            }
            return true;
        }
        record.setMessage(redactor.redact(record.getMessage()));
        Object[] parameters = record.getParameters();
        if (parameters != null) {
            Object[] redacted = new Object[parameters.length];
            for (int i = 0; i < parameters.length; i++) {
                redacted[i] = parameters[i] instanceof CharSequence text ? redactor.redact(text.toString()) : parameters[i];
            }
            record.setParameters(redacted);
        }
        if (record.getThrown() != null) {
            record.setThrown(redactThrowable(record.getThrown(), redactor));
        }
        return true;
    }

    public static Throwable redactThrowable(Throwable t, SecretRedactor redactor) {
        if (t == null) {
            return null;
        }
        String originalClass = t.getClass().getName();
        String message = t.getMessage();
        String redactedMessage = message != null ? redactor.redact(message) : null;
        Throwable cause = redactThrowable(t.getCause(), redactor);
        Throwable redacted = new Throwable(redactedMessage, cause) {
            @Override
            public String toString() {
                String msg = getLocalizedMessage();
                return msg != null ? (originalClass + ": " + msg) : originalClass;
            }
        };
        redacted.setStackTrace(t.getStackTrace());
        for (Throwable suppressed : t.getSuppressed()) {
            redacted.addSuppressed(redactThrowable(suppressed, redactor));
        }
        return redacted;
    }
}
