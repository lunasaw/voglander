import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.SQLException;

/** Synthetic checks; run against a fresh disposable database only. */
public class SqlDialectSmoke {
    public static void main(String... args) throws Exception {
        if (args.length < 1) throw new IllegalArgumentException("Pass the ordered dialect migration files");
        var url = requiredEnv("TIANYAN_SMOKE_JDBC");
        if (!url.startsWith("jdbc:sqlite:") && !url.startsWith("jdbc:mysql://127.0.0.1:")
            && !url.startsWith("jdbc:postgresql://127.0.0.1:")) {
            throw new IllegalArgumentException("Use SQLite or an isolated loopback database");
        }
        try (var db = DriverManager.getConnection(url, System.getenv().getOrDefault("TIANYAN_SMOKE_USER", ""),
                System.getenv().getOrDefault("TIANYAN_SMOKE_PASSWORD", ""));
            var sql = db.createStatement()) {
            for (int pass = 0; pass < 2; pass++) {
                for (String file : args) {
                    String script = Files.readString(Path.of(file)).replaceAll("(?m)^\\s*--[^\\r\\n]*", "");
                    for (String stmt : script.split(";")) {
                        if (!stmt.isBlank()) sql.execute(stmt);
                    }
                }
            }
            check(db, "select count(*) from ty_actor", 0);
            sql.executeUpdate("insert into ty_actor(owner_id,cursor_secret,feed_head,seeded,created_ms) values ('fixture-a','synthetic',0,1,0)");
            sql.executeUpdate("insert into ty_actor(owner_id,cursor_secret,feed_head,seeded,created_ms) values ('fixture-b','synthetic',0,1,0)");
            db.setAutoCommit(false);
            sql.executeUpdate("update ty_actor set feed_head=1 where owner_id='fixture-a' and feed_head=0");
            sql.executeUpdate("insert into ty_feed(owner_id,seq,event_type,payload,published_ms) values ('fixture-a',1,'event.upsert','{}',0)");
            db.rollback();
            check(db, "select count(*) from ty_feed", 0);
            check(db, "select feed_head from ty_actor where owner_id='fixture-a'", 0);
            db.commit();
            sql.executeUpdate("update ty_actor set feed_head=1 where owner_id='fixture-a' and feed_head=0");
            sql.executeUpdate("insert into ty_feed(owner_id,seq,event_type,payload,published_ms) values ('fixture-a',1,'event.upsert','{}',0)");
            db.commit();
            check(db, "select count(*) from ty_feed where owner_id='fixture-b'", 0);
            check(db, "select feed_head from ty_actor where owner_id='fixture-a'", 1);
            db.commit();
            try {
                sql.executeUpdate("insert into ty_feed(owner_id,seq,event_type,payload,published_ms) values ('fixture-a',1,'event.upsert','{}',0)");
                throw new AssertionError("duplicate cursor must be rejected");
            } catch (SQLException conflict) {
                String state = conflict.getSQLState();
                if (!(conflict instanceof SQLIntegrityConstraintViolationException)
                    && !(state != null && state.startsWith("23"))
                    && !(url.startsWith("jdbc:sqlite:") && conflict.getErrorCode() == 19)) throw conflict;
                db.rollback();
            }
            check(db, "select count(*) from ty_feed where owner_id='fixture-a'", 1);
            db.commit();
            check(db, "select count(*) from ty_task_region_snapshot", 0);
            sql.executeUpdate("""
                insert into ty_track_task(owner_id,task_id,request_digest,target_type,target_ref,region_code,region_version,camera_ids,
                    state,cleanup_state,fence,revision,next_step,window_num,created_ms,updated_ms)
                values ('fixture-a','shared','test','VEHICLE_DEMO','V-01','440100','fixture-v1','A','STOPPED','DONE',1,1,0,0,0,0),
                       ('fixture-b','shared','test','VEHICLE_DEMO','V-01','440100','fixture-v1','A','STOPPED','DONE',1,1,0,0,0,0)
                """);
            sql.executeUpdate("insert into ty_task_region_snapshot(owner_id,task_id,region_path) values ('fixture-a','shared','[]')");
            String snapshots = "select count(*) from ty_track_task t left join ty_task_region_snapshot s "
                + "on s.owner_id=t.owner_id and s.task_id=t.task_id ";
            check(db, snapshots + "where t.owner_id='fixture-a' and s.region_path is not null", 1);
            check(db, snapshots + "where t.owner_id='fixture-b' and s.region_path is null", 1);
            db.commit();
            var engine = db.getMetaData();
            System.out.printf("%s %s: two migration passes, atomic rollback, scope predicate, scoped region snapshot/legacy row and duplicate cursor PASS%n",
                engine.getDatabaseProductName(), engine.getDatabaseProductVersion());
        }
    }
    private static String requiredEnv(String name) {
        var value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + name);
        return value;
    }
    private static void check(Connection db, String query, int expected) throws SQLException {
        try (var stmt = db.createStatement(); var result = stmt.executeQuery(query)) {
            if (!result.next() || result.getInt(1) != expected) throw new AssertionError("Unexpected count or cursor");
        }
    }
}
