package jchaos.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import jchaos.config.PrivateFiles;
import org.flywaydb.core.Flyway;
import org.sqlite.SQLiteConfig;

/**
 * SQLite implementation of {@link StateStore} (architecture 3.1, 14.1): one write connection owned by one dedicated
 * writer thread, and a small pool of read-only connections. WAL, {@code busy_timeout=5000}, {@code foreign_keys=ON};
 * {@code synchronous} is {@code NORMAL} and raised to {@code FULL} for the transactions that ask for
 * {@link Durability#FULL}. The schema comes from the Flyway migrations in {@code db/migration}.
 */
public final class SqliteStateStore extends SqlReader implements StateStore {

    static final int READ_CONNECTIONS = 4;
    private static final int BUSY_TIMEOUT_MS = 5000;
    private static final long POOL_WAIT_SECONDS = 30;
    private static final long CLOSE_WAIT_SECONDS = 30;

    private final Connection writeConnection;
    private final SqliteWriter writer;
    private final ExecutorService writerThread;
    private final BlockingQueue<Connection> readPool = new ArrayBlockingQueue<>(READ_CONNECTIONS);
    private final List<Connection> allReadConnections = new ArrayList<>();
    private volatile boolean closed;
    private volatile Thread writerThreadRef;

    private SqliteStateStore(Path databasePath, Clock clock) throws SQLException {
        super(databasePath);
        this.writeConnection = open(databasePath, false);
        this.writer = new SqliteWriter(databasePath, writeConnection, clock);
        for (int i = 0; i < READ_CONNECTIONS; i++) {
            Connection read = open(databasePath, true);
            allReadConnections.add(read);
            readPool.add(read);
        }
        this.writerThread = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "jchaos-state-writer");
            thread.setDaemon(true);
            writerThreadRef = thread;
            return thread;
        });
    }

    /**
     * Applies the Flyway migrations to {@code databaseFile} (creating it) and opens the store.
     *
     * @throws StoreException if the database cannot be created, migrated or opened
     */
    public static SqliteStateStore open(Path databaseFile, Clock clock) {
        try {
            // Owner-only from the first byte: SQLite would create the file with the umask of the process, and gives
            // the -wal and -shm files the mode of the database file.
            PrivateFiles.createFile(databaseFile);
            migrate(databaseFile);
            return new SqliteStateStore(databaseFile, clock);
        } catch (IOException | SQLException | RuntimeException e) {
            throw new StoreException("cannot open the state database", e);
        }
    }

    private static void migrate(Path databaseFile) {
        Flyway.configure()
                .dataSource("jdbc:sqlite:" + databaseFile.toAbsolutePath(), null, null)
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    /** Opens a connection with the pragmas of architecture 14.1. */
    static Connection open(Path databaseFile, boolean readOnly) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.setJournalMode(SQLiteConfig.JournalMode.WAL);
        config.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);
        config.setBusyTimeout(BUSY_TIMEOUT_MS);
        config.enforceForeignKeys(true);
        Connection connection = config.createConnection("jdbc:sqlite:" + databaseFile.toAbsolutePath());
        if (readOnly) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA query_only = ON");
            } catch (SQLException e) {
                connection.close();
                throw e;
            }
        }
        return connection;
    }

    // ---- writes

    @Override
    public <T> T write(Durability durability, Function<StateWriter, T> work) {
        if (Thread.currentThread() == writerThreadRef) {
            throw new IllegalStateException("write() called from inside a write transaction");
        }
        Future<T> result;
        try {
            result = writerThread.submit(() -> inTransaction(durability, work));
        } catch (RejectedExecutionException e) {
            throw new StoreException("the state store is closed", e);
        }
        try {
            return result.get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new StoreException("state database write failed", cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StoreException("interrupted while waiting for the state writer", e);
        }
    }

    private <T> T inTransaction(Durability durability, Function<StateWriter, T> work) {
        try {
            exec("PRAGMA synchronous = " + (durability == Durability.FULL ? "FULL" : "NORMAL"));
            exec("BEGIN IMMEDIATE");
        } catch (SQLException e) {
            throw new StoreException("cannot begin a state transaction", e);
        }
        try {
            T value = work.apply(writer);
            exec("COMMIT");
            return value;
        } catch (RuntimeException | Error e) {
            rollback(e);
            throw e;
        } catch (SQLException e) {
            StoreException failure = new StoreException("cannot commit a state transaction", e);
            rollback(failure);
            throw failure;
        }
    }

    private void rollback(Throwable failure) {
        try {
            exec("ROLLBACK");
        } catch (SQLException e) {
            // Nothing left to roll back (for example the failed COMMIT already ended the transaction).
            failure.addSuppressed(e);
        }
    }

    private void exec(String sql) throws SQLException {
        try (Statement statement = writeConnection.createStatement()) {
            statement.execute(sql);
        }
    }

    // ---- reads

    @Override
    <T> T read(SqlFunction<Connection, T> work) {
        if (closed) {
            throw new StoreException("the state store is closed");
        }
        Connection connection;
        try {
            connection = readPool.poll(POOL_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StoreException("interrupted while waiting for a read connection", e);
        }
        if (connection == null) {
            throw new StoreException("no read connection became free");
        }
        try {
            return work.apply(connection);
        } catch (SQLException e) {
            throw new StoreException("state database query failed", e);
        } finally {
            readPool.add(connection);
        }
    }

    // ---- backup and close

    @Override
    public void backupTo(Path target) {
        Path absolute = target.toAbsolutePath();
        if (Files.exists(absolute)) {
            throw new IllegalArgumentException("backup target exists: " + absolute);
        }
        if (absolute.toString().indexOf('\n') >= 0) {
            throw new IllegalArgumentException("invalid backup target");
        }
        read(connection -> {
            try (Statement statement = connection.createStatement()) {
                // The sqlite-jdbc extension that wraps the SQLite online backup API.
                statement.executeUpdate("backup to " + absolute);
            }
            return null;
        });
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        writerThread.shutdown();
        try {
            if (!writerThread.awaitTermination(CLOSE_WAIT_SECONDS, TimeUnit.SECONDS)) {
                writerThread.shutdownNow();
            }
        } catch (InterruptedException e) {
            writerThread.shutdownNow();
            Thread.currentThread().interrupt();
        }
        List<Connection> all = new ArrayList<>(allReadConnections);
        all.add(writeConnection);
        for (Connection connection : all) {
            try {
                connection.close();
            } catch (SQLException e) {
                // Closing a connection of a store that is going away: nothing more to do.
            }
        }
    }
}
