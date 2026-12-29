package io.github.lunasaw.voglander.manager.monitoring;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;

import io.github.lunasaw.voglander.common.enums.monitoring.MonitoringDataState;
import io.github.lunasaw.voglander.common.monitoring.MonitoringMetric;
import io.github.lunasaw.voglander.manager.service.impl.AlarmServiceImpl;
import io.github.lunasaw.voglander.manager.service.impl.DeviceChannelServiceImpl;
import io.github.lunasaw.voglander.manager.service.impl.DeviceServiceImpl;
import io.github.lunasaw.voglander.manager.service.impl.MediaNodeServiceImpl;
import io.github.lunasaw.voglander.manager.service.impl.MediaSessionServiceImpl;
import io.github.lunasaw.voglander.manager.service.impl.MonitoringMetricSnapshotServiceImpl;
import io.github.lunasaw.voglander.repository.mapper.AlarmMapper;
import io.github.lunasaw.voglander.repository.mapper.DeviceChannelMapper;
import io.github.lunasaw.voglander.repository.mapper.DeviceMapper;
import io.github.lunasaw.voglander.repository.mapper.MediaNodeMapper;
import io.github.lunasaw.voglander.repository.mapper.MediaSessionMapper;
import io.github.lunasaw.voglander.repository.mapper.MonitoringMetricSnapshotMapper;
import io.github.lunasaw.voglander.repository.monitoring.MonitoringEventStore;

/** 默认使用临时 SQLite 文件。显式指定本地 PostgreSQL 探针时，每个用例独享一个临时 schema。 */
class MonitoringMetricPersistenceTest {
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Transactions {}

    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private final String schema = "metrics_" + UUID.randomUUID().toString().replace("-", "");
    private JdbcTemplate postgres;
    private JdbcTemplate jdbc;
    private MonitoringMetricService sampler;

    @BeforeEach
    void start(@TempDir Path directory) throws Exception {
        DataSource source = database(directory);
        jdbc = new JdbcTemplate(source);
        var config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        var mappers = List.of(DeviceMapper.class, DeviceChannelMapper.class, MediaNodeMapper.class,
            MediaSessionMapper.class, AlarmMapper.class, MonitoringMetricSnapshotMapper.class);
        mappers.forEach(config::addMapper);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setConfiguration(config);
        factory.setDataSource(source);
        var sessions = new SqlSessionTemplate(factory.getObject());
        var beans = context.getBeanFactory();
        beans.registerSingleton("dataSource", source);
        beans.registerSingleton("jdbcTemplate", jdbc);
        beans.registerSingleton("transactionManager", new DataSourceTransactionManager(source));
        mappers.forEach(type -> beans.registerSingleton(type.getName(), sessions.getMapper(type)));
        context.register(Transactions.class, MonitoringMetricService.class, MonitoringSnapshotManager.class,
            MonitoringEventStore.class, MonitoringMetricSnapshotServiceImpl.class, DeviceServiceImpl.class,
            DeviceChannelServiceImpl.class, MediaNodeServiceImpl.class, MediaSessionServiceImpl.class, AlarmServiceImpl.class);
        context.refresh();
        sampler = context.getBean(MonitoringMetricService.class);
        assertTrue(AopUtils.isAopProxy(sampler));
    }

    private DataSource database(Path directory) throws Exception {
        String port = System.getenv("VOG_TEST_MONITORING_PG_PORT");
        if (port == null) {
            var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("metrics.db"));
            new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql"),
                new ClassPathResource("db/migration/sqlite/1.0.48-event-platform-prerequisites.sql"),
                new ClassPathResource("db/migration/sqlite/1.0.49-device-events.sql"),
                new ClassPathResource("db/migration/sqlite/1.0.55-monitoring.sql")).execute(source);
            return source;
        }
        int pgPort = Integer.parseInt(port);
        String password = System.getenv("VOG_TEST_MONITORING_PG_PASSWORD");
        assertTrue(pgPort > 0 && pgPort <= 65535 && password != null && !password.isBlank(),
            "PostgreSQL 测试需要显式配置隔离实例的端口和密码");
        var source = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:" + pgPort + "/probe",
            "probe", password);
        var template = new JdbcTemplate(source);
        template.execute("CREATE SCHEMA " + schema);
        postgres = template;
        source.setSchema(schema);
        assertEquals(schema, postgres.queryForObject("SELECT current_schema()", String.class));
        var sql = Files.isDirectory(Path.of("sql")) ? Path.of("sql") : Path.of("../sql");
        for (String file : List.of("voglander-postgresql.sql", "migrations/1.0.13-regional-media.sql",
            "migration/postgresql/1.0.48-event-platform-prerequisites.sql",
            "migration/postgresql/1.0.49-device-events.sql", "migration/postgresql/1.0.55-monitoring.sql")) {
            postgres.execute(Files.readString(sql.resolve(file)));
        }
        return source;
    }

    @AfterEach
    void close() {
        context.close();
        if (postgres != null) postgres.execute("DROP SCHEMA " + schema + " CASCADE");
    }

    @Test
    void commitsAllMetricsAndCountsOnlyEnabledNodes() {
        jdbc.update("""
            INSERT INTO tb_media_node(server_id, host, secret, enabled, status, keepalive)
            VALUES ('healthy', '127.0.0.1', '', 1, 1, ?), ('disabled', '127.0.0.1', '', 0, 0, 0)
            """, System.currentTimeMillis());
        sampler.sampleNow();

        assertEquals(Arrays.stream(MonitoringMetric.values()).map(MonitoringMetric::getKey).sorted().toList(),
            jdbc.queryForList("SELECT metric_key FROM tb_monitoring_metric_snapshot ORDER BY metric_key", String.class));
        assertEquals(100D, jdbc.queryForObject("""
            SELECT value FROM tb_monitoring_metric_snapshot
            WHERE metric_key='zlm.node_health_rate' AND state='FRESH' AND reason IS NULL
            """, Double.class));
        assertEquals(0D, jdbc.queryForObject("""
            SELECT value FROM tb_monitoring_metric_snapshot WHERE metric_key='event.recent_count' AND state='FRESH'
            """, Double.class));
        assertDimensions(8);
    }

    @Test
    void snapshotManagerWritesSystemDimensionsInTransaction() {
        var manager = context.getBean(MonitoringSnapshotManager.class);
        var tx = new TransactionTemplate(context.getBean(DataSourceTransactionManager.class));
        tx.executeWithoutResult(status -> manager.insert(new MonitoringSnapshotManager.Sample(
            "sample", "device.online_count", BigDecimal.ONE, MonitoringDataState.FRESH,
            "device", System.currentTimeMillis(), LocalDateTime.now(), null)));
        assertDimensions(1);
    }

    @Test
    void secondWriteFailureRollsBackBatchAndAllowsRetry() {
        jdbc.execute("CREATE UNIQUE INDEX one_per_instant ON tb_monitoring_metric_snapshot(observed_at)");
        var failure = assertThrows(DataAccessException.class, sampler::sampleNow);
        var sql = assertInstanceOf(SQLException.class, failure.getMostSpecificCause());
        if (postgres == null) {
            assertEquals(19, sql.getErrorCode()); // SQLITE_CONSTRAINT
        } else {
            assertEquals("23505", sql.getSQLState()); // unique_violation
        }
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_monitoring_metric_snapshot", Integer.class));
        jdbc.execute("DROP INDEX one_per_instant");
        sampler.sampleNow();
        assertDimensions(8);
    }

    @Test
    void ignoredInsertRollsBackEarlierMetricsAndAllowsRetry() {
        // Simulate a driver reporting zero affected rows without throwing a database exception.
        if (postgres == null) {
            jdbc.execute("""
                CREATE TRIGGER ignore_after_first BEFORE INSERT ON tb_monitoring_metric_snapshot
                WHEN EXISTS (SELECT 1 FROM tb_monitoring_metric_snapshot)
                BEGIN SELECT RAISE(IGNORE); END
                """);
        } else {
            postgres.execute("""
                CREATE FUNCTION ignore_after_first() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN
                    IF EXISTS (SELECT 1 FROM tb_monitoring_metric_snapshot) THEN RETURN NULL; END IF;
                    RETURN NEW;
                END; $$
                """);
            postgres.execute("""
                CREATE TRIGGER ignore_after_first BEFORE INSERT ON tb_monitoring_metric_snapshot
                FOR EACH ROW EXECUTE FUNCTION ignore_after_first()
                """);
        }
        String count = "SELECT COUNT(*) FROM tb_monitoring_metric_snapshot";
        assertThrows(IllegalStateException.class, sampler::sampleNow,
            () -> "Committed rows after ignored insert: " + jdbc.queryForObject(count, Integer.class));
        assertEquals(0, jdbc.queryForObject(count, Integer.class));
        jdbc.execute("DROP TRIGGER ignore_after_first" + (postgres == null ? "" : " ON tb_monitoring_metric_snapshot"));
        sampler.sampleNow();
        assertDimensions(8);
    }

    private void assertDimensions(int count) {
        var rows = context.getBean(MonitoringMetricSnapshotMapper.class).selectList(null);
        assertEquals(count, rows.size());
        if (postgres != null) {
            assertEquals(count, postgres.queryForObject("""
                SELECT COUNT(*) FROM tb_monitoring_metric_snapshot WHERE jsonb_typeof(dimensions) = 'object'
                """, Integer.class));
        }
        for (var row : rows) {
            assertNotNull(row.getCreatedAt());
            assertEquals("SYSTEM", JSON.parseObject(row.getDimensions()).getString("scope"));
        }
    }
}
