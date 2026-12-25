package io.github.lunasaw.voglander.repository.config;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteConnection;

/**
 * Per-connection SQLite foreign key enforcement and transaction mode helpers.
 * <p>
 * SQLite ignores {@code PRAGMA foreign_keys = ON} inside an active transaction.
 * Therefore every SQLite write connection must enable and read back {@code PRAGMA foreign_keys = 1}
 * outside any transaction before beginning {@code BEGIN IMMEDIATE}; if a connection is already
 * inside a transaction with foreign keys disabled, this helper fails closed.
 */
public final class SqliteForeignKeys {

    private SqliteForeignKeys() {}

    /**
     * Enables {@code PRAGMA foreign_keys = ON} when outside a transaction and verifies
     * that {@code PRAGMA foreign_keys} reads back as {@code 1}.
     * Fails closed with {@link IllegalStateException} if foreign keys are not active.
     */
    public static void enableAndVerify(Connection connection) throws SQLException {
        if (connection == null) {
            throw new IllegalArgumentException("SQLite connection must not be null");
        }
        if (connection.getAutoCommit()) {
            try (Statement stmt = connection.createStatement()) {
                stmt.execute("PRAGMA foreign_keys = ON");
            }
        }
        verifyEnabled(connection);
    }

    /**
     * Reads back {@code PRAGMA foreign_keys} on the given connection and fails closed if not {@code 1}.
     */
    public static void verifyEnabled(Connection connection) throws SQLException {
        int value = readForeignKeysFlag(connection);
        if (value != 1) {
            throw new IllegalStateException(
                "SQLite PRAGMA foreign_keys is not enabled (readback=" + value
                    + "); foreign keys must be enabled outside transactions before writing");
        }
    }

    /**
     * Returns {@code true} iff {@code PRAGMA foreign_keys} currently reads back as {@code 1}.
     */
    public static boolean isEnabled(Connection connection) throws SQLException {
        return readForeignKeysFlag(connection) == 1;
    }

    /**
     * Configures the xerial {@link SQLiteConnection} transaction mode (e.g. {@code IMMEDIATE})
     * before {@link Connection#setAutoCommit(boolean)} begins a transaction.
     *
     * @return the previous transaction mode, or {@code null} if the connection does not unwrap to {@link SQLiteConnection}
     */
    public static SQLiteConfig.TransactionMode setTransactionMode(Connection connection,
                                                                  SQLiteConfig.TransactionMode mode) throws SQLException {
        if (connection == null || mode == null || !connection.isWrapperFor(SQLiteConnection.class)) {
            return null;
        }
        SQLiteConnection sqlite = connection.unwrap(SQLiteConnection.class);
        SQLiteConfig.TransactionMode previous = sqlite.getConnectionConfig().getTransactionMode();
        sqlite.getConnectionConfig().setTransactionMode(mode);
        return previous;
    }

    private static int readForeignKeysFlag(Connection connection) throws SQLException {
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery("PRAGMA foreign_keys")) {
            return rs.next() ? rs.getInt(1) : -1;
        }
    }
}
