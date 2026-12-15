package io.github.lunasaw.voglander.repository.cascade;

import java.util.Optional;
import java.util.UUID;

import javax.sql.DataSource;

import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;

/** 对端的登记事实，与本地资源绑定和 INVITE 票据分开保存。 */
public final class CascadePeerOfferStore {
    private final JdbcTemplate jdbc;

    public CascadePeerOfferStore(DataSource source) {
        this(new JdbcTemplate(source));
    }

    public CascadePeerOfferStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(UUID attempt, String localSite, String peerSite, String peerRole, UUID owner) {
        jdbc.update("INSERT INTO tb_cascade_peer_offer (attempt_id,local_site,peer_site,peer_role,peer_owner_epoch)"
            + " VALUES (?,?,?,?,?)", attempt.toString(), localSite, peerSite, peerRole, owner.toString());
    }

    public Optional<UUID> owner(UUID attempt, String localSite, String peerSite, String peerRole) {
        return jdbc.query("SELECT peer_owner_epoch FROM tb_cascade_peer_offer"
                + " WHERE attempt_id=? AND local_site=? AND peer_site=? AND peer_role=?",
            (rs, row) -> UUID.fromString(rs.getString(1)), attempt.toString(), localSite, peerSite, peerRole)
            .stream().findFirst();
    }

    public static boolean isDuplicateInsert(DataAccessException error) {
        if (error instanceof DuplicateKeyException) {
            return true;
        }
        return error instanceof UncategorizedSQLException uncategorized
            && uncategorized.getSQLException() instanceof SQLiteException sqlite
            && (sqlite.getResultCode() == SQLiteErrorCode.SQLITE_CONSTRAINT_PRIMARYKEY
                || sqlite.getResultCode() == SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE);
    }
}
