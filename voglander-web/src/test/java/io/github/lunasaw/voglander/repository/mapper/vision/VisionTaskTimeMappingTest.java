package io.github.lunasaw.voglander.repository.mapper.vision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;

/** pgJDBC cannot read a TEXT result as LocalDateTime. Check the JDBC types, even when H2 would coerce the values. */
class VisionTaskTimeMappingTest {

    private static MybatisConfiguration configuration(String dialect) {
        var source = new DriverManagerDataSource("jdbc:h2:mem:;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        var config = new MybatisConfiguration(new Environment("vision", new JdbcTransactionFactory(), source));
        config.setDatabaseId(dialect);
        config.addMapper(VisionPipelineTaskMapper.class);
        config.addMapper(VisionTemplateTaskMapper.class);
        return config;
    }

    private static void migrate(Connection connection) throws Exception {
        var root = Path.of("").toAbsolutePath();
        while (root != null && !Files.isDirectory(root.resolve("sql/migration/postgresql"))) {
            root = root.getParent();
        }
        if (root == null) throw new IllegalStateException("Missing PostgreSQL migrations");
        for (String file : new String[]{"1.0.60-vision-plugin-runtime.sql", "1.0.63-vision-template.sql"}) {
            ScriptUtils.executeSqlScript(connection, new FileSystemResource(root.resolve("sql/migration/postgresql/" + file)));
        }
    }

    private static void assertTypes(Connection connection, MybatisConfiguration config, Class<?> mapper,
                                    String method, int jdbcType, String... columns) throws Exception {
        String sql = config.getMappedStatement(mapper.getName() + "." + method).getBoundSql(Map.of()).getSql();
        try (var statement = connection.prepareStatement(sql)) {
            var result = statement.getMetaData();
            Map<String, Integer> types = new HashMap<>();
            for (int index = 1; index <= result.getColumnCount(); index++) {
                types.put(result.getColumnLabel(index), result.getColumnType(index));
            }
            for (String column : columns) {
                assertEquals(jdbcType, types.get(column), column);
            }
        }
    }

    @Test
    void bindingReadsNullableAndFractionalTimesWithoutChangingTheRelease() throws Exception {
        var config = configuration("postgresql");
        try (var session = new MybatisSqlSessionFactoryBuilder().build(config).openSession()) {
            Connection connection = session.getConnection();
            migrate(connection);
            try (var statement = connection.createStatement()) {
                statement.executeUpdate("""
                    INSERT INTO tb_vision_pipeline_task(task_id,orchestration_id,release_id,release_sha256,plan_sha256,
                      device_id,channel_id,source_mode,latest_frame_at,create_time,update_time)
                    VALUES ('task','root','v1','graph','plan','d','c','DEVICE_CHANNEL','2026-01-02T03:04:05.123456',
                      '2026-01-02 03:04:00','2026-01-02 03:04:06')
                    """);
            }
            assertTypes(connection, config, VisionPipelineTaskMapper.class, "selectById", Types.TIMESTAMP,
                "latest_frame_at", "last_invalid_at", "create_time", "update_time");
            var task = session.getMapper(VisionPipelineTaskMapper.class).selectById("task");
            assertEquals("v1", task.getReleaseId());
            assertEquals(LocalDateTime.parse("2026-01-02T03:04:05.123456"), task.getLatestFrameAt());
            assertNull(task.getLastInvalidAt());
            assertEquals(LocalDateTime.parse("2026-01-02T03:04:00"), task.getCreateTime());
            assertEquals(LocalDateTime.parse("2026-01-02T03:04:06"), task.getUpdateTime());
        }
    }

    @Test
    void pageExposesObservationAsTimestampOnlyOnPostgres() throws Exception {
        var config = configuration("postgresql");
        try (var connection = config.getEnvironment().getDataSource().getConnection();
             var statement = connection.createStatement()) {
            migrate(connection);
            statement.execute("CREATE TABLE tb_user(id BIGINT, status INTEGER)");
            statement.execute("CREATE TABLE tb_biz_task_execution(task_id TEXT, state TEXT, schedule_version INTEGER)");
            statement.execute("""
                CREATE TABLE tb_biz_task(task_id TEXT, task_type TEXT, biz_key TEXT, task_mode TEXT, subject_type TEXT,
                  subject_id TEXT, owner_type TEXT, owner_id TEXT, state TEXT, schedule_version INTEGER, create_time TEXT)
                """);
            assertTypes(connection, config, VisionTemplateTaskMapper.class, "page", Types.TIMESTAMP, "last_observed_at");
            for (String dialect : new String[]{"sqlite", "mysql"}) {
                var other = configuration(dialect);
                assertTypes(connection, other, VisionTemplateTaskMapper.class, "page", Types.VARCHAR, "last_observed_at");
                assertTypes(connection, other, VisionPipelineTaskMapper.class, "selectById", Types.VARCHAR,
                    "latest_frame_at", "last_invalid_at", "create_time", "update_time");
            }
        }
    }
}
