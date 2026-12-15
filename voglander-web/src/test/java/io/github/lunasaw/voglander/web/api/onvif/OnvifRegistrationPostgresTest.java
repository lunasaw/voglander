package io.github.lunasaw.voglander.web.api.onvif;

import static io.github.lunasaw.voglander.web.api.onvif.OnvifRegistrationFailureTest.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.util.PSQLException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.IsolationLevelDataSourceAdapter;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Uses a disposable loopback PostgreSQL fixture. Each case owns a fresh schema. */
@EnabledIfEnvironmentVariable(named = "VOG_TEST_ONVIF_PG_PORT", matches = "[0-9]+")
class OnvifRegistrationPostgresTest {
    private final String schema = "reg_" + UUID.randomUUID().toString().replace("-", "");
    private final OnvifRegistrationFailureTest app = new OnvifRegistrationFailureTest();
    private JdbcTemplate admin;
    private String shadow;
    private RacingJdbc db;

    private void prepare(int isolation) throws Exception {
        var source = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"
            + System.getenv("VOG_TEST_ONVIF_PG_PORT") + "/probe", "probe", System.getenv("VOG_TEST_ONVIF_PG_PASSWORD"));
        new JdbcTemplate(source).execute("CREATE SCHEMA " + schema);
        admin = new JdbcTemplate(source);
        source.setSchema(schema);
        var isolated = new IsolationLevelDataSourceAdapter();
        isolated.setTargetDataSource(source);
        isolated.setIsolationLevel(isolation);
        db = new RacingJdbc(isolated, isolation);
        var root = Files.isDirectory(Path.of("sql")) ? Path.of("sql") : Path.of("../sql");
        createTable(root.resolve("voglander-postgresql.sql"), "CREATE TABLE tb_device\n");
        createTable(root.resolve("migration/postgresql/1.0.12-onvif-devices.sql"), "CREATE TABLE IF NOT EXISTS tb_onvif_device ");
        app.db = db;
        app.open(OnvifRegistryTestFixture.registry(db));
    }

    private void createTable(Path file, String declaration) throws Exception {
        String sql = Files.readString(file).replace("\r\n", "\n");
        int start = sql.indexOf(declaration);
        assertTrue(start >= 0);
        db.execute(sql.substring(start, sql.indexOf(';', start)));
    }

    @AfterEach
    void close() {
        app.close();
        if (admin != null) admin.execute("DROP SCHEMA " + schema + " CASCADE");
        if (shadow != null) admin.execute("DROP SCHEMA " + shadow + " CASCADE");
    }

    @Test
    void repeatableReadPostRetainsConflict() throws Exception {
        prepare(Connection.TRANSACTION_REPEATABLE_READ);
        compete(false, 409);
    }

    @Test
    void repeatableReadPutRetainsConflict() throws Exception {
        prepare(Connection.TRANSACTION_REPEATABLE_READ);
        compete(true, 409);
    }

    @Test
    void renamedTargetIndexRetainsConflictUnderRepeatableRead() throws Exception {
        prepare(Connection.TRANSACTION_REPEATABLE_READ);
        renameTarget();
        compete(false, 409);
        assertEquals("Arbitrary Site Key", db.error.getServerErrorMessage().getConstraint());
    }

    @Test
    void readCommittedStillUsesTheActualHolderWithMixedIndexes() throws Exception {
        mixedIndexes(Connection.TRANSACTION_READ_COMMITTED);
        compete(false, 409);
        assertEquals("label_only", db.error.getServerErrorMessage().getConstraint());
        assertEquals(0, db.rechecks);
    }

    private void mixedIndexes(int isolation) throws Exception {
        prepare(isolation);
        renameTarget();
        db.execute("ALTER TABLE tb_onvif_device DROP CONSTRAINT \"Arbitrary Site Key\"");
        db.execute("CREATE UNIQUE INDEX label_only ON tb_onvif_device(label)");
        db.execute("ALTER TABLE tb_onvif_device ADD UNIQUE(server_id, endpoint)");
        app.request(null, "Follower", "node-a", "https://192.0.2.3/onvif/device_service", "write", 200, "操作成功");
    }

    @Test
    void repeatableReadMixedPostUsesTheCommittedHolder() throws Exception {
        mixedIndexes(Connection.TRANSACTION_REPEATABLE_READ);
        compete(false, 409);
        db.assertRecheck("node-b", B);
    }

    @Test
    void repeatableReadMixedPutUsesTheCommittedHolder() throws Exception {
        mixedIndexes(Connection.TRANSACTION_REPEATABLE_READ);
        compete(true, 409);
        db.assertRecheck("node-b", B);
    }

    @Test
    void repeatableReadRejectsALabelOnlyConflict() throws Exception {
        mixedIndexes(Connection.TRANSACTION_REPEATABLE_READ);
        compete(false, "node-a", 500);
        db.assertRecheck("node-a", B);
    }

    @Test
    void repeatableReadPutOnAnotherNodeStillRejectsOnlyTheLabel() throws Exception {
        mixedIndexes(Connection.TRANSACTION_REPEATABLE_READ);
        compete(true, "node-a", 500);
        db.assertRecheck("node-a", B);
    }

    @Test
    void serializableSelfIsNotAnotherHolder() throws Exception {
        mixedIndexes(Connection.TRANSACTION_SERIALIZABLE);
        var id = app.create();
        var before = app.snapshot();
        app.request(id, "Follower", "node-a", A, "write", 500, FAILURE);
        db.assertRecheck("node-a", A);
        assertEquals(before, app.snapshot());
    }

    @Test
    void holderThatMovedBeforeTheRecheckIsNotADuplicate() throws Exception {
        mixedIndexes(Connection.TRANSACTION_REPEATABLE_READ);
        db.moveWinner = true;
        compete(false, 500);
        db.assertRecheck("node-b", B);
    }

    @Test
    void failedRecheckPreservesTheOriginalViolationAndRollsBack() throws Exception {
        mixedIndexes(Connection.TRANSACTION_REPEATABLE_READ);
        db.failRead = true;
        compete(true, 500);
        db.assertRecheck("node-b", B);
        assertSame(db.error, db.original.getMostSpecificCause());
        assertArrayEquals(new Throwable[]{db.unavailable}, db.original.getSuppressed());
    }

    @Test
    void outerTransactionDoesNotBorrowASecondConnection() throws Exception {
        mixedIndexes(Connection.TRANSACTION_REPEATABLE_READ);
        var before = app.snapshot();
        var outer = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        outer.executeWithoutResult(status -> {
            assertDoesNotThrow(() -> { app.request(null, "Follower", "node-a", B, "write", 500, FAILURE); });
            assertTrue(status.isRollbackOnly());
            status.setRollbackOnly();
        });
        assertEquals(0, db.rechecks);
        assertEquals(before, app.snapshot());
    }

    @Test
    void backgroundRejectionDoesNotRunTheManualRecheck() throws Exception {
        mixedIndexes(Connection.TRANSACTION_REPEATABLE_READ);
        var before = app.snapshot();
        var failure = assertThrows(ResponseStatusException.class, () -> app.enrollment.save(null, "Follower", "node-a", B));
        assertEquals(409, failure.getStatusCode().value());
        assertEquals(DUPLICATE, failure.getReason());
        assertEquals(0, db.rechecks);
        assertEquals(before, app.snapshot());
    }

    @Test
    void repeatableReadTriggerOnAnotherTableCannotStartARecheck() throws Exception {
        prepare(Connection.TRANSACTION_REPEATABLE_READ);
        db.execute("CREATE TABLE unrelated (server_id text, endpoint text, UNIQUE(server_id, endpoint))");
        createTrigger("unrelated");
        compete(true, 500);
        assertEquals(0, db.rechecks);
    }

    @Test
    void triggerInAnotherSchemaCannotBorrowTheTargetIndexName() throws Exception {
        shadowTrigger(Connection.TRANSACTION_READ_COMMITTED);
    }

    @Test
    void repeatableReadShadowTriggerCannotStartARecheck() throws Exception {
        shadowTrigger(Connection.TRANSACTION_REPEATABLE_READ);
    }

    private void shadowTrigger(int isolation) throws Exception {
        prepare(isolation);
        renameTarget();
        db.execute("CREATE SCHEMA " + schema + "_other");
        shadow = schema + "_other";
        db.execute("CREATE TABLE " + shadow + ".tb_onvif_device (server_id text, endpoint text, "
            + "CONSTRAINT \"Arbitrary Site Key\" UNIQUE(server_id, endpoint))");
        createTrigger(shadow + ".tb_onvif_device");
        compete(true, 500);
        assertEquals(0, db.rechecks);
        assertEquals(shadow, db.error.getServerErrorMessage().getSchema());
        assertEquals("tb_onvif_device", db.error.getServerErrorMessage().getTable());
        assertEquals("Arbitrary Site Key", db.error.getServerErrorMessage().getConstraint());
    }

    @Test
    void triggerOnAnotherTableCannotBorrowAConcurrentEndpointConflict() throws Exception {
        prepare(Connection.TRANSACTION_READ_COMMITTED);
        db.execute("CREATE TABLE unrelated (server_id text, endpoint text, UNIQUE(server_id, endpoint))");
        createTrigger("unrelated");
        compete(false, 500);
        assertEquals("unrelated", db.error.getServerErrorMessage().getTable());
    }

    @Test
    void readCommittedPostRejectsConflictOnUnrelatedAddress() throws Exception {
        unrelatedAddress(Connection.TRANSACTION_READ_COMMITTED, false);
    }

    @Test
    void readCommittedPutRejectsConflictOnUnrelatedAddress() throws Exception {
        unrelatedAddress(Connection.TRANSACTION_READ_COMMITTED, true);
    }

    @Test
    void repeatableReadPostRejectsConflictOnUnrelatedAddress() throws Exception {
        unrelatedAddress(Connection.TRANSACTION_REPEATABLE_READ, false);
    }

    @Test
    void repeatableReadPutRejectsConflictOnUnrelatedAddress() throws Exception {
        unrelatedAddress(Connection.TRANSACTION_REPEATABLE_READ, true);
    }

    private void unrelatedAddress(int isolation, boolean edit) throws Exception {
        prepare(isolation);
        String owner = app.create();
        db.execute("""
            CREATE FUNCTION reserve_other() RETURNS trigger LANGUAGE plpgsql AS $body$
            BEGIN
                INSERT INTO tb_onvif_device (id, label, server_id, endpoint)
                SELECT 'other', 'Other', server_id, endpoint FROM tb_onvif_device WHERE label = 'Camera';
                RETURN NEW;
            END
            $body$
            """);
        db.execute("""
            CREATE TRIGGER reserve_other BEFORE INSERT OR UPDATE ON tb_onvif_device
            FOR EACH ROW WHEN (NEW.label = 'Follower') EXECUTE FUNCTION reserve_other()
            """);
        var before = app.snapshot();
        app.request(edit ? owner : null, "Follower", "node-b", B, "write", 500, FAILURE);
        assertEquals(before, app.snapshot());
        assertEquals("23505", db.error.getSQLState());
        assertEquals("tb_onvif_device", db.error.getServerErrorMessage().getTable());
        app.assertLinked(owner, "Camera", "node-a", A, 8080);
    }

    @Test
    void catalogFailureDoesNotStartAnotherRead() throws Exception {
        mixedIndexes(Connection.TRANSACTION_REPEATABLE_READ);
        db.breakCatalog = true;
        compete(false, 500);
        assertEquals(0, db.rechecks);
        assertArrayEquals(new Throwable[]{db.unavailable}, db.original.getSuppressed());
    }

    private void createTrigger(String relation) {
        db.execute("INSERT INTO " + relation + " VALUES ('reserved', 'reserved')");
        db.execute("""
            CREATE FUNCTION guard_label() RETURNS trigger LANGUAGE plpgsql AS $body$
            BEGIN
                INSERT INTO %s VALUES ('reserved', 'reserved');
                RETURN NEW;
            END
            $body$
            """.formatted(relation));
        db.execute("""
            CREATE TRIGGER guard_label BEFORE INSERT OR UPDATE ON tb_onvif_device
            FOR EACH ROW WHEN (NEW.label = 'Follower') EXECUTE FUNCTION guard_label()
            """);
    }

    private void renameTarget() {
        String quoted = db.queryForObject("""
            SELECT quote_ident(conname) FROM pg_catalog.pg_constraint
            WHERE conrelid = 'tb_onvif_device'::regclass AND contype = 'u'
            """, String.class);
        db.execute("ALTER TABLE tb_onvif_device RENAME CONSTRAINT " + quoted + " TO \"Arbitrary Site Key\"");
    }

    private void compete(boolean edit, int expected) throws Exception {
        compete(edit, "node-b", expected);
    }

    private void compete(boolean edit, String followerNode, int expected) throws Exception {
        String first = edit ? app.create() : null;
        String second = edit ? app.request(null, "Other", "node-b", A, "write", 200, "操作成功").get("id").asText() : null;
        var executor = Executors.newSingleThreadExecutor();
        db.pauseNextWrite.set(true);
        try {
            var loser = executor.submit(() -> app.request(second, "Follower", followerNode, B, "write",
                expected, expected == 409 ? DUPLICATE : FAILURE));
            assertTrue(db.prechecked.await(10, TimeUnit.SECONDS));
            var winner = app.request(first, "Winner", "node-b", B, "write", 200, "操作成功");
            var committed = app.snapshot();
            String winnerId = winner.get("id").asText();
            if (db.moveWinner) {
                db.beforeRead = () -> {
                    assertEquals(committed, app.snapshot());
                    app.enrollment.save(winnerId, "Moved", "node-a", B);
                };
            }
            db.committed.countDown();
            try {
                loser.get(15, TimeUnit.SECONDS);
            } catch (ExecutionException failure) {
                if (failure.getCause() instanceof AssertionError assertion) throw assertion;
                throw failure;
            } finally {
                assertNotNull(db.error);
                assertEquals("23505", db.error.getSQLState());
                var evidence = db.error.getServerErrorMessage();
                assertNotNull(evidence);
                System.out.printf("PG %s isolation=%d sqlstate=%s relation=%s.%s index=%s%n",
                    edit ? "PUT" : "POST", db.isolation, db.error.getSQLState(), evidence.getSchema(),
                    evidence.getTable(), evidence.getConstraint());
                if (db.moveWinner) {
                    app.assertLinked(winnerId, "Moved", "node-a", B, 443);
                } else {
                    assertEquals(committed, app.snapshot());
                    app.assertLinked(winnerId, "Winner", "node-b", B, 443);
                }
                if (edit) app.assertLinked(second, "Other", "node-b", A, 8080);
            }
        } finally {
            db.committed.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    /** Pause the first writer immediately after the real lookup, before either table changes. */
    private static final class RacingJdbc extends JdbcTemplate {
        final AtomicBoolean pauseNextWrite = new AtomicBoolean();
        final CountDownLatch prechecked = new CountDownLatch(1);
        final CountDownLatch committed = new CountDownLatch(1);
        volatile PSQLException error;
        DataAccessException original;
        final DataAccessException unavailable = new DataRetrievalFailureException("fixture_internal");
        Thread failedThread;
        Connection failedConnection;
        int completion = -1;
        int rechecks;
        List<Object> key;
        boolean breakCatalog;
        boolean failRead;
        boolean moveWinner;
        Runnable beforeRead;
        final int isolation;

        RacingJdbc(DataSource source, int isolation) {
            super(source);
            this.isolation = isolation;
        }

        void assertRecheck(String node, String address) {
            assertEquals("23505", error.getSQLState());
            assertEquals("label_only", error.getServerErrorMessage().getConstraint());
            assertEquals(1, rechecks);
            assertEquals(List.of(node, address), key);
        }

        @Override
        public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
            if (breakCatalog && sql.contains("pg_catalog.pg_index")) throw unavailable;
            return super.queryForList(sql, elementType, args);
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            if (Thread.currentThread() == failedThread && args.length == 2 && sql.contains("server_id = ? AND endpoint = ?")) {
                assertEquals(TransactionSynchronization.STATUS_ROLLED_BACK, completion);
                assertFalse(TransactionSynchronizationManager.hasResource(getDataSource()));
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                try {
                    assertTrue(failedConnection.isClosed());
                } catch (SQLException failure) {
                    throw new AssertionError(failure);
                }
                rechecks++;
                key = List.of(args);
                System.out.printf("Recheck level=%d rolledBack=true released=true count=%d%n", isolation, rechecks);
                if (beforeRead != null) {
                    failedThread = null;
                    beforeRead.run();
                }
                if (failRead) throw unavailable;
            }
            return super.query(sql, mapper, args);
        }

        @Override
        public int update(String sql, Object... args) {
            if (pauseNextWrite.getAndSet(false)) {
                assertEquals(isolation, execute((ConnectionCallback<Integer>) Connection::getTransactionIsolation).intValue());
                prechecked.countDown();
                try {
                    assertTrue(committed.await(15, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }
            try {
                return super.update(sql, args);
            } catch (DataAccessException failure) {
                if (failure.getMostSpecificCause() instanceof PSQLException pg) {
                    original = failure;
                    error = pg;
                    failedThread = Thread.currentThread();
                    var holder = (ConnectionHolder) TransactionSynchronizationManager.getResource(getDataSource());
                    failedConnection = holder.getConnection();
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override public void afterCompletion(int status) { completion = status; }
                    });
                }
                throw failure;
            }
        }
    }
}
