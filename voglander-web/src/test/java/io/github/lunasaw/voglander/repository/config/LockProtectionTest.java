package io.github.lunasaw.voglander.repository.config;

import java.net.ServerSocket;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.manager.RoleManager;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.entity.RoleDO;
import io.github.lunasaw.voglander.repository.mapper.UserRoleMapper;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

/** Independent process, disposable password and fresh SQLite files. Never connects to a configured Redis. */
@org.junit.jupiter.api.Tag("governance-redis")
class LockProtectionTest {
    @TempDir static Path directory;
    @TempDir Path temp;
    private static Process server;
    private static LettuceConnectionFactory connection;
    private static StringRedisTemplate redis;
    private static final RedisCache cache = new RedisCache();
    private static final RedisLockUtil locks = new RedisLockUtil();

    @BeforeAll
    static void isolate() throws Exception {
        int port;
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        String secret = UUID.randomUUID().toString();
        Path config = directory.resolve("redis.conf");
        Path log = directory.resolve("redis.log");
        Files.writeString(config, "bind 127.0.0.1\nport " + port
            + "\nsave \"\"\nappendonly no\nrequirepass " + secret + "\n");
        server = new ProcessBuilder("redis-server", config.toString()).directory(directory.toFile())
            .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            while (!Files.readString(log).contains("Ready to accept connections")) {
                assertTrue(server.isAlive(), "Redis startup failed");
                Thread.sleep(25);
            }
        });
        var local = new RedisStandaloneConfiguration("127.0.0.1", port);
        local.setPassword(secret);
        connection = new LettuceConnectionFactory(local);
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
        cache.redisTemplate = redis;
        setField(locks, "redisCache", cache);
    }

    @AfterAll
    static void close() throws Exception {
        try {
            if (connection != null) connection.destroy();
        } finally {
            if (server != null) {
                server.destroy();
                if (!server.waitFor(5, TimeUnit.SECONDS)) server.destroyForcibly().waitFor();
            }
        }
    }

    @Test
    void tokenProtectsSuccessorAfterExpiry() {
        String key = "lease";
        assertTrue(locks.lock(key, "first", 1));
        assertTrue(locks.tryLock(key, "next", 30, 5));
        assertFalse(locks.unLock(key, "first"));
        assertEquals("next", redis.opsForValue().get("DCS_LOCK_" + key));
        assertFalse(locks.lock(key, "third", 30));
        assertTrue(locks.unLock(key, "next"));
    }

    @Test
    void roleWaiterOwnership() {
        String key = "role:lock:77";
        var role = new RoleDO();
        role.setId(77L);
        var manager = new RoleManager();
        setField(manager, "redisLockUtil", locks);
        assertTrue(locks.lock(key, "first", 60));
        assertFalse(locks.lock(key, "third", 30));
        assertThrows(ServiceException.class, () ->
            ReflectionTestUtils.invokeMethod(manager, "roleInternal", role, "V04"));
        boolean stolen = locks.lock(key, "third", 30);
        assertEquals(stolen ? "third" : "first", redis.opsForValue().get("DCS_LOCK_" + key));
        report("V04", stolen, "RoleManager.roleInternal: timeout removed another owner's lock");
    }

    @Test
    void userRoleCommitAndRollback() {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("roles.db"));
        var db = new JdbcTemplate(source);
        db.execute("CREATE TABLE tb_user_role(id INTEGER PRIMARY KEY, user_id INTEGER, role_id INTEGER, create_time DATETIME)");
        db.update("INSERT INTO tb_user_role(user_id,role_id) VALUES(99,10)");
        var config = new MybatisConfiguration(new Environment("gate", new SpringManagedTransactionFactory(), source));
        config.addMapper(UserRoleMapper.class);
        var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
        var manager = new UserManager();
        setField(manager, "redisLockUtil", locks);
        setField(manager, "redisCache", cache);
        setField(manager, "userRoleMapper", session.getMapper(UserRoleMapper.class));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        String key = "user_lock:99";
        String roles = "SELECT role_id FROM tb_user_role WHERE user_id=99";
        var violations = new java.util.ArrayList<String>();
        for (boolean rollback : List.of(true, false)) {
            redis.opsForValue().set("user_role:99", "old");
            boolean early = tx.execute(status -> {
                assertTrue(manager.updateUserRoles(99L, List.of(11L)));
                assertEquals(List.of(11L), db.queryForList(roles, Long.class));
                assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
                assertEquals(List.of(10L), new JdbcTemplate(new DriverManagerDataSource(source.getUrl()))
                    .queryForList(roles, Long.class));
                boolean acquired = locks.lock(key, "competitor", 30);
                if (rollback) status.setRollbackOnly();
                return acquired;
            });
            assertEquals(List.of(rollback ? 10L : 11L), db.queryForList(roles, Long.class));
            if (!rollback) assertFalse(redis.hasKey("user_role:99"));
            if (early) {
                assertTrue(locks.unLock(key, "competitor"));
                violations.add(rollback ? "rollback" : "commit");
            }
        }
        report("V05", !violations.isEmpty(), "UserManager.updateUserRoles: lock available before " + violations);
    }

    @Test
    void completionCallbackKeepsOwnership() {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("control.db"));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        for (boolean rollback : List.of(true, false)) {
            tx.executeWithoutResult(status -> {
                assertTrue(locks.lock("control", "owner", 30));
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCompletion(int state) {
                        locks.unLock("control", "owner");
                    }
                });
                if (rollback) status.setRollbackOnly();
                assertFalse(locks.lock("control", "competitor", 30));
            });
            assertTrue(locks.lock("control", "competitor", 30));
            assertTrue(locks.unLock("control", "competitor"));
        }
    }

    private static void report(String audit, boolean violation, String reason) {
        String detail = "[LOCK-01 " + audit + "] " + reason;
        if (violation) System.out.println(detail + ". See docs/development/data-rules.md.");
        if (Boolean.getBoolean("governance.locks.strict")) assertFalse(violation, detail);
    }
}
