package io.github.lunasaw.voglander.repository.cascade;

import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.UncategorizedSQLException;

/** The primary JDBC error code also covers ordinary busy locks, which must not be replayed. */
public final class CascadeBindingConflict {
    private CascadeBindingConflict() {
    }

    public static boolean isStaleSnapshot(DataAccessException failure) {
        return failure instanceof UncategorizedSQLException sql
            && sql.getSQLException() instanceof SQLiteException sqlite
            && sqlite.getResultCode() == SQLiteErrorCode.SQLITE_BUSY_SNAPSHOT;
    }
}
