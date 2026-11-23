package jchaos.store;

import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The only way to write SQLite (implementation guide 13.1.1). Owns the single write connection and serialises every
 * write transaction through one dedicated writer thread (architecture 3.1), and keeps separate read connections for
 * the {@link StateReader} queries. Components never hold their own connections.
 *
 * <p>The database is {@code $JCHAOS_HOME/state.db}, in WAL mode with {@code busy_timeout=5000} and
 * {@code foreign_keys=ON}. Schema changes are numbered Flyway migrations, applied at startup.
 */
public interface StateStore extends StateReader, AutoCloseable {

    /**
     * Runs {@code work} as one write transaction on the writer thread and returns its result. The transaction commits
     * when {@code work} returns and rolls back when it throws (the exception is rethrown unchanged). The work must be
     * short and must not call GitHub, git or Podman: it holds the single writer.
     *
     * @param durability the {@code synchronous} level for this transaction
     */
    <T> T write(Durability durability, Function<StateWriter, T> work);

    /** {@link #write} for work without a result. */
    default void run(Durability durability, Consumer<StateWriter> work) {
        write(durability, writer -> {
            work.accept(writer);
            return null;
        });
    }

    /** Appends one event in its own {@link Durability#NORMAL} transaction and returns its id. */
    default long appendEvent(NewEvent event) {
        return write(Durability.NORMAL, writer -> writer.appendEvent(event));
    }

    /**
     * Copies the database to {@code target} with SQLite's online backup (architecture 3.4.5). {@code target} must not
     * exist.
     */
    void backupTo(Path target);

    /** Drains the writer thread and closes every connection. */
    @Override
    void close();
}
