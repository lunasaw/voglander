package io.github.lunasaw.voglander.web.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import io.github.lunasaw.voglander.common.util.PasswordUtils;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.mapper.MenuMapper;
import io.github.lunasaw.voglander.repository.mapper.RoleMapper;
import io.github.lunasaw.voglander.repository.mapper.RoleMenuMapper;
import io.github.lunasaw.voglander.repository.mapper.UserMapper;
import io.github.lunasaw.voglander.repository.mapper.UserRoleMapper;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

class UserInitializerTest {
    @EnableTransactionManagement
    static class Transactions {
    }

    @TempDir
    Path directory;
    private JdbcTemplate db;
    private UserMapper mapper;
    private DataSourceTransactionManager transactions;
    private final String configured = UUID.randomUUID().toString();

    @BeforeEach
    void setup() {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("bootstrap.db"));
        db = new JdbcTemplate(source);
        transactions = new DataSourceTransactionManager(source);
        db.execute("""
            CREATE TABLE tb_user (id INTEGER PRIMARY KEY, username TEXT UNIQUE, password TEXT, nickname TEXT,
                email TEXT, phone TEXT, avatar TEXT, status INTEGER, last_login TIMESTAMP, extend TEXT,
                create_time TIMESTAMP, update_time TIMESTAMP)
            """);
        var cfg = new MybatisConfiguration(new Environment("bootstrap", new SpringManagedTransactionFactory(), source));
        cfg.addMapper(UserMapper.class);
        mapper = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg)).getMapper(UserMapper.class);
    }

    private void start(String value) throws Exception {
        try (var context = new AnnotationConfigApplicationContext()) {
            var sources = context.getEnvironment().getPropertySources();
            sources.remove("systemProperties");
            sources.remove("systemEnvironment");
            if (value != null) {
                sources.addFirst(new MapPropertySource("fixture", Map.of("voglander.bootstrap.admin-password", value)));
            }
            context.registerBean(DataSourceTransactionManager.class, () -> transactions);
            context.registerBean(UserMapper.class, () -> mapper);
            context.getBeanFactory().registerSingleton(UserRoleMapper.class.getName(), mock(UserRoleMapper.class));
            context.getBeanFactory().registerSingleton(RoleMapper.class.getName(), mock(RoleMapper.class));
            context.getBeanFactory().registerSingleton(RoleMenuMapper.class.getName(), mock(RoleMenuMapper.class));
            context.getBeanFactory().registerSingleton(MenuMapper.class.getName(), mock(MenuMapper.class));
            context.getBeanFactory().registerSingleton(RedisCache.class.getName(), mock(RedisCache.class));
            context.getBeanFactory().registerSingleton(RedisLockUtil.class.getName(), mock(RedisLockUtil.class));
            context.register(Transactions.class, UserManager.class, UserInitializer.class);
            context.refresh();
            context.getBean(UserInitializer.class).run();
        }
    }

    private String stored() {
        return db.queryForObject("SELECT password FROM tb_user WHERE username='admin'", String.class);
    }

    private int count() {
        return db.queryForObject("SELECT COUNT(*) FROM tb_user", Integer.class);
    }

    @Test
    void missingAndEmptySettingCreateOnceThenRotateOnlyLegacyValue() throws Exception {
        start(null);
        String original = stored();
        start("");
        assertTrue(original.equals(stored()));
        assertEquals(1, db.queryForObject("""
            SELECT COUNT(*) FROM tb_user WHERE status=1 AND nickname='系统管理员'
            AND email='admin@voglander.com' AND create_time IS NOT NULL AND update_time IS NOT NULL
            """, Integer.class));
        db.update("UPDATE tb_user SET status=0, nickname='legacy', extend='history'");
        start(configured);
        String changed = stored();
        assertTrue(PasswordUtils.matches(configured, changed));
        start(UUID.randomUUID().toString());
        assertTrue(changed.equals(stored()));
        assertEquals(1, count());
        assertEquals(1, db.queryForObject("""
            SELECT COUNT(*) FROM tb_user WHERE status=0 AND nickname='legacy' AND extend='history'
            """, Integer.class));
    }

    @Test
    void existingNonDefaultUserAndCustomAdminArePreserved() throws Exception {
        db.update("INSERT INTO tb_user(username, nickname) VALUES ('ordinary', 'history')");
        start(configured);
        assertTrue(PasswordUtils.matches(configured, stored()));
        String original = stored();
        start(null);
        start(UUID.randomUUID().toString());
        assertEquals(2, count());
        assertTrue(original.equals(stored()));
        assertEquals("history", db.queryForObject("SELECT nickname FROM tb_user WHERE username='ordinary'", String.class));
    }

    @Test
    void invalidSettingRejectsBeforeCreationAndOnRestart() throws Exception {
        assertThrows(IllegalStateException.class, () -> start(configured.substring(0, 15)));
        assertEquals(0, count());
        start(configured.substring(0, 16));
        assertTrue(PasswordUtils.matches(configured.substring(0, 16), stored()));
        String original = stored();
        assertThrows(IllegalStateException.class, () -> start(configured.substring(0, 15)));
        assertTrue(original.equals(stored()));
    }

    @Test
    void zeroInsertKeepsNonFatalOutcomeButZeroRotationRejects() throws Exception {
        db.execute("CREATE TRIGGER ignored BEFORE INSERT ON tb_user BEGIN SELECT RAISE(IGNORE); END");
        start(configured);
        assertEquals(0, count());
        db.execute("DROP TRIGGER ignored");
        start("");
        String original = stored();
        db.execute("CREATE TRIGGER ignored BEFORE UPDATE ON tb_user BEGIN SELECT RAISE(IGNORE); END");
        var error = assertThrows(IllegalStateException.class, () -> start(configured));
        assertTrue(error.getCause() instanceof IllegalStateException);
        assertTrue(original.equals(stored()));
    }

    @Test
    void databaseFailureOnlyBlocksConfiguredStartup() throws Exception {
        db.execute("CREATE TRIGGER rejected BEFORE INSERT ON tb_user BEGIN SELECT RAISE(ABORT, 'rejected'); END");
        start("");
        var events = mock(TransactionExecutionListener.class);
        transactions.addListener(events);
        assertThrows(IllegalStateException.class, () -> start(configured));
        verify(events).beforeBegin(any());
        verify(events).afterRollback(any(), isNull());
        assertEquals(0, count());
    }

    @ParameterizedTest
    @EnumSource(value = SQLiteErrorCode.class, names = {"SQLITE_BUSY", "SQLITE_BUSY_SNAPSHOT"})
    void retriesAdminRotationInFreshTransaction(SQLiteErrorCode conflict) throws Exception {
        assertEquals("wal", db.queryForObject("PRAGMA journal_mode=WAL", String.class));
        start("");
        var events = mock(TransactionExecutionListener.class);
        transactions.addListener(events);
        try (var writer = db.getDataSource().getConnection(); var statement = writer.createStatement()) {
            writer.setAutoCommit(false);
            assertEquals(1, statement.executeUpdate("UPDATE tb_user SET nickname='concurrent', status=0"));
            if (conflict == SQLiteErrorCode.SQLITE_BUSY) {
                // Keep the write lock until the first bootstrap transaction has rolled back.
                doAnswer(call -> {
                    writer.commit();
                    return null;
                }).when(events).afterRollback(any(), isNull());
            } else {
                // Pin the first read snapshot before the concurrent update commits.
                doAnswer(call -> {
                    assertEquals(1, count());
                    writer.commit();
                    return null;
                }).doNothing().when(events).afterBegin(any(), isNull());
            }
            start(configured);
        }
        verify(events, times(2)).beforeBegin(any());
        verify(events).afterRollback(any(), isNull());
        verify(events).afterCommit(any(), isNull());
        assertTrue(PasswordUtils.matches(configured, stored()));
        assertEquals(1, db.queryForObject(
            "SELECT COUNT(*) FROM tb_user WHERE nickname='concurrent' AND status=0", Integer.class));
    }

    @Test
    void persistentWriterLockFailsConfiguredStartupAfterSixAttempts() throws Exception {
        assertEquals("wal", db.queryForObject("PRAGMA journal_mode=WAL", String.class));
        var events = mock(TransactionExecutionListener.class);
        transactions.addListener(events);
        try (var writer = db.getDataSource().getConnection(); var statement = writer.createStatement()) {
            writer.setAutoCommit(false);
            assertEquals(1, statement.executeUpdate("INSERT INTO tb_user(username) VALUES ('writer')"));
            var failure = assertThrows(IllegalStateException.class, () -> start(configured));
            var sqlite = assertInstanceOf(SQLiteException.class, NestedExceptionUtils.getMostSpecificCause(failure));
            assertEquals(SQLiteErrorCode.SQLITE_BUSY, sqlite.getResultCode());
            writer.rollback();
        }
        verify(events, times(6)).beforeBegin(any());
        verify(events, times(6)).afterRollback(any(), isNull());
        assertEquals(0, count());
    }

    @Test
    void initializationParticipatesInOuterRollback() {
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            try {
                start(configured);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            assertEquals(1, count());
            status.setRollbackOnly();
        });
        assertEquals(0, count());
    }
}
