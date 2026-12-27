package jchaos.store;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import org.sqlite.SQLiteConfig;

/**
 * A read-only opener for {@code jchaosctl status}, {@code jobs} and {@code doctor} (architecture 3.3, 10.2): it never
 * writes, never migrates and works while the daemon runs or is down. One connection, guarded by a lock.
 */
public final class ReadOnlyState extends SqlReader implements AutoCloseable {

    private final Connection connection;

    private ReadOnlyState(Path databasePath, Connection connection) {
        super(databasePath);
        this.connection = connection;
    }

    /**
     * @throws StoreException if the database does not exist or cannot be opened
     */
    public static ReadOnlyState open(Path databaseFile) {
        if (!java.nio.file.Files.isRegularFile(databaseFile)) {
            throw new StoreException("no state database at " + databaseFile);
        }
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        config.setBusyTimeout(5000);
        try {
            Connection connection = config.createConnection("jdbc:sqlite:" + databaseFile.toAbsolutePath());
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA query_only = ON");
            } catch (SQLException e) {
                connection.close();
                throw e;
            }
            return new ReadOnlyState(databaseFile, connection);
        } catch (SQLException e) {
            throw new StoreException("cannot open the state database read-only", e);
        }
    }

    @Override
    <T> T read(SqlFunction<Connection, T> work) {
        synchronized (connection) {
            try {
                return work.apply(connection);
            } catch (SQLException e) {
                throw new StoreException("state database query failed", e);
            }
        }
    }

    @Override
    public void close() {
        try {
            connection.close();
        } catch (SQLException e) {
            throw new StoreException("cannot close the state database", e);
        }
    }
}
