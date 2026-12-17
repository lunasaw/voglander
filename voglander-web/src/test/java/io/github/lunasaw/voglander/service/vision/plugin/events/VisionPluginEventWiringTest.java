package io.github.lunasaw.voglander.service.vision.plugin.events;

import io.github.lunasaw.voglander.web.api.vision.plugin.events.NativeVisionPluginTaskReadAccess;
import io.github.lunasaw.voglander.web.api.vision.plugin.events.VisionPluginTaskPlanningConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteDataSource;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

final class VisionPluginEventWiringTest {
    @TempDir Path directory;

    @Test void defaultManagerIsUnchangedAndCommitFailureReleasesConnections() throws Exception {
        verify(false);
    }

    @Test void compatibleManagerIsSharedAcrossBothWritersAndResumesOuterTransaction() throws Exception {
        verify(true);
    }

    private void verify(boolean rollbackOnCommitFailure) throws Exception {
        var sqlite = new SQLiteDataSource();
        sqlite.setUrl("jdbc:sqlite:" + directory.resolve("spring.sqlite"));
        VisionPluginTaskPlanningSqliteTest.migrate(sqlite);
        VisionPluginTaskPlanningSqliteTest.seedPublished(sqlite);
        try (var c = sqlite.getConnection(); var statement = c.createStatement()) {
            ScriptUtils.executeSqlScript(c, new FileSystemResource("../sql/migration/sqlite/1.0.31-vision-plugin-native-task.sql"));
            statement.executeUpdate("""
                INSERT INTO tb_biz_task(task_id,task_type,task_name,task_mode,state,payload,payload_version,
                    owner_type,owner_id,organization_id)
                VALUES ('one','VISION_PLUGIN','fixture','ONCE','RUNNING','fixture',1,'USER','7','local-test')
                """);
        }
        var source = new RecordingSource(sqlite);
        var shared = new CountingTransactions(source);
        shared.setRollbackOnCommitFailure(rollbackOnCommitFailure);
        try (var spring = new AnnotationConfigApplicationContext()) {
            spring.getEnvironment().getPropertySources().addFirst(new MapPropertySource("events", Map.of(
                "voglander.vision.plugins.native-runtime-binding-enabled", "true",
                "voglander.vision.plugins.task-planning-enabled", "true",
                "voglander.vision-plugins.site-key", "local-test")));
            spring.registerBean("dataSource", DataSource.class, () -> source);
            spring.registerBean("transactionManager", DataSourceTransactionManager.class, () -> shared);
            spring.registerBean(VisionPluginTaskPlanning.TrustedProjection.class, VisionPluginTaskPlanningSqliteTest::provider);
            spring.registerBean(VisionPluginRuntimeTask.PublishedCpuProfileLookup.class, () ->
                (site, id, version, profile, detector) -> Optional.of(new VisionPluginRuntimeTask.PublishedProfile(
                    id, version, "a".repeat(64), profile, detector, "CPU")));
            spring.register(NativeVisionPluginTaskReadAccess.class, VisionPluginTaskPlanningConfiguration.class);
            spring.refresh();
            var plans = spring.getBean("visionPluginTaskPlanning", VisionPluginTaskPlanning.class);
            var runtime = spring.getBean("nativeVisionPluginRuntime", VisionPluginRuntimeTask.class);
            var req = new VisionPluginTaskPlanning.Request("held", "safe.synthetic", "1.0.0",
                "fixture.presence", "linux.cpu", null, null);
            var outer = new TransactionTemplate(shared);
            outer.executeWithoutResult(status -> {
                var held = TransactionSynchronizationManager.getResource(source);
                assertNotNull(held);
                assertDoesNotThrow(() -> runtime.bind(7, "one", req.pluginId(), req.version(), req.profileId(), req.detectorId()));
                assertSame(held, TransactionSynchronizationManager.getResource(source));
                assertTrue(assertDoesNotThrow(() -> plans.create(7, "ok", req)).created());
                assertSame(held, TransactionSynchronizationManager.getResource(source));
                assertEquals(1, source.active);
                status.setRollbackOnly();
            });
            assertEquals(0, source.active);
            assertTrue(runtime.mayRead(7, "one"));
            assertEquals(1, plans.list(7, 5).size());
            source.actions.clear();
            source.failCommit = true;
            assertSame(source.failure, assertThrows(SQLException.class, () -> plans.create(7, "retry", req)));
            assertEquals(List.of("commit", "rollback", "close"), source.actions);
            assertEquals(0, source.active);
            assertFalse(TransactionSynchronizationManager.hasResource(source));
            source.failCommit = false;
            assertEquals(1, new JdbcTemplate(sqlite).queryForObject("SELECT COUNT(*) FROM tb_vision_plugin_task_plan", Integer.class));
            assertTrue(plans.create(7, "retry", req).created());
            assertEquals(2, plans.list(7, 5).size());
            assertEquals(rollbackOnCommitFailure, shared.isRollbackOnCommitFailure());
            // Outer transaction plus four writes when the shared manager offers the required commit semantics.
            assertEquals(rollbackOnCommitFailure ? 5 : 1, shared.started);
        }
        assertEquals(0, source.active);
        assertFalse(TransactionSynchronizationManager.hasResource(source));
    }

    private static final class CountingTransactions extends DataSourceTransactionManager {
        private int started;
        CountingTransactions(DataSource source) { super(source); }
        @Override protected void doBegin(Object transaction, TransactionDefinition definition) {
            super.doBegin(transaction, definition);
            started++;
        }
    }

    private static final class RecordingSource extends DelegatingDataSource {
        private final List<String> actions = new ArrayList<>();
        private final SQLException failure = new SQLException("induced commit failure");
        private boolean failCommit;
        private int active;

        RecordingSource(DataSource source) { super(source); }

        @Override public Connection getConnection() throws SQLException {
            var connection = super.getConnection();
            active++;
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if (name.equals("commit") || name.equals("rollback") || name.equals("close")) actions.add(name);
                    if (name.equals("commit") && failCommit) throw failure;
                    try {
                        Object result = method.invoke(connection, args);
                        if (name.equals("close") && connection.isClosed()) active--;
                        return result;
                    } catch (InvocationTargetException ex) {
                        throw ex.getCause();
                    }
                });
        }
    }
}
