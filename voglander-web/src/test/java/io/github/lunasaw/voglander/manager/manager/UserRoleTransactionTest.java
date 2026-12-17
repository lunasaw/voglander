package io.github.lunasaw.voglander.manager.manager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import javax.sql.DataSource;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.mapper.UserRoleMapper;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

class UserRoleTransactionTest {

    private static final long USER_ID = 99L;
    private static final String LOCK_KEY = "user_lock:99";
    private static final String OWNER_TOKEN = "owner-token";
    private static final List<String> CACHE_KEYS = List.of("user:99", "user_role:99", "user_permission:99", "user_menu:99");
    private static final List<Long> INITIAL_ROLES = List.of(10L);
    private static final String ROLE_QUERY = "SELECT role_id FROM tb_user_role WHERE user_id = ? ORDER BY role_id";
    private static final String REJECT_INSERT = """
        CREATE TRIGGER reject_role BEFORE INSERT ON tb_user_role
        WHEN NEW.role_id = 12
        BEGIN SELECT RAISE(ABORT, 'fixture rejected role'); END
        """;
    private static final String REJECT_DELETE = """
        CREATE TRIGGER reject_role BEFORE DELETE ON tb_user_role
        WHEN OLD.role_id = 10
        BEGIN SELECT RAISE(ABORT, 'fixture rejected role'); END
        """;

    @TempDir
    Path directory;

    @Test
    void updateUserRolesKeepsOwnershipUntilCompletion() {
        assertEntryPoint(manager -> manager.updateUserRoles(USER_ID, List.of(11L, 12L)),
            true, List.of(11L, 12L), REJECT_INSERT);
    }

    @Test
    void deleteUserRolesKeepsOwnershipUntilCompletion() {
        assertEntryPoint(manager -> manager.deleteUserRolesByUserId(USER_ID), 1, List.of(), REJECT_DELETE);
    }

    @Test
    void batchInsertUserRolesKeepsOwnershipUntilCompletion() {
        assertEntryPoint(manager -> manager.batchInsertUserRoles(USER_ID, List.of(11L, 12L)),
            2, List.of(10L, 11L, 12L), REJECT_INSERT);
    }

    private void assertEntryPoint(Function<UserManager, Object> write, Object result, List<Long> writtenRoles,
                                  String rejectSql) {
        var committed = new Fixture("commit", true);
        committed.observeCompletion(writtenRoles);
        committed.tx.executeWithoutResult(status -> {
            assertEquals(result, write.apply(committed.manager));
            committed.assertPending(writtenRoles);
        });
        assertEquals(writtenRoles, committed.rolesOutside());
        for (String key : CACHE_KEYS) {
            verify(committed.cache).deleteKey(key);
        }
        verifyNoMoreInteractions(committed.cache);
        committed.verifyReleased();

        var rolledBack = new Fixture("rollback", true);
        rolledBack.observeCompletion(INITIAL_ROLES);
        rolledBack.tx.executeWithoutResult(status -> {
            assertEquals(result, write.apply(rolledBack.manager));
            rolledBack.assertPending(writtenRoles);
            status.setRollbackOnly();
        });
        assertEquals(INITIAL_ROLES, rolledBack.rolesOutside());
        verifyNoInteractions(rolledBack.cache);
        rolledBack.verifyReleased();

        var broken = new Fixture("mapper-failure", true);
        broken.db.execute(rejectSql);
        broken.observeCompletion(INITIAL_ROLES);
        assertThrows(DataAccessException.class, () -> write.apply(broken.manager));
        assertEquals(INITIAL_ROLES, broken.rolesOutside());
        verifyNoInteractions(broken.cache);
        broken.verifyReleased();

        var busy = new Fixture("lock-denied", false);
        assertThrows(ServiceException.class, () -> write.apply(busy.manager));
        assertEquals(INITIAL_ROLES, busy.rolesOutside());
        verifyNoInteractions(busy.cache);
        busy.verifyAcquisitionAttempt();
        verifyNoMoreInteractions(busy.locks);
    }

    private final class Fixture {
        private final RedisLockUtil locks = mock(RedisLockUtil.class);
        private final RedisCache cache = mock(RedisCache.class);
        private final AtomicBoolean held = new AtomicBoolean();
        private final UserManager manager;
        private final JdbcTemplate db;
        private final JdbcTemplate outside;
        private final CompletionTrackingTransactionManager txManager;
        private final TransactionTemplate tx;

        private Fixture(String name, boolean acquired) {
            String url = "jdbc:sqlite:" + directory.resolve(name + ".db");
            var source = new DriverManagerDataSource(url);
            db = new JdbcTemplate(source);
            outside = new JdbcTemplate(new DriverManagerDataSource(url));
            db.execute("CREATE TABLE tb_user_role (id INTEGER PRIMARY KEY, user_id INTEGER, role_id INTEGER, create_time DATETIME)");
            db.update("INSERT INTO tb_user_role (user_id, role_id) VALUES (?, ?)", USER_ID, INITIAL_ROLES.get(0));
            var cfg = new MybatisConfiguration(new Environment("roles", new SpringManagedTransactionFactory(), source));
            cfg.addMapper(UserRoleMapper.class);
            var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
            var target = new UserManager();
            setField(target, "userRoleMapper", session.getMapper(UserRoleMapper.class));
            setField(target, "redisLockUtil", locks);
            setField(target, "redisCache", cache);

            txManager = new CompletionTrackingTransactionManager(source);
            tx = new TransactionTemplate(txManager);
            var advice = new TransactionInterceptor();
            advice.setTransactionManager(txManager);
            advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
            var factory = new ProxyFactory(target);
            factory.addAdvice(advice);
            manager = (UserManager) factory.getProxy();

            doCallRealMethod().when(locks).acquireForWrite(LOCK_KEY, 5);
            when(locks.generateLockValue()).thenReturn(OWNER_TOKEN);
            doCallRealMethod().when(locks).tryLock(LOCK_KEY, OWNER_TOKEN, 5);
            when(locks.tryLock(LOCK_KEY, OWNER_TOKEN, 30, 5)).thenAnswer(invocation -> {
                assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
                return acquired && held.compareAndSet(false, true);
            });
        }

        private void observeCompletion(List<Long> expected) {
            doAnswer(invocation -> {
                assertEquals("committed", txManager.completion);
                assertTrue(held.get(), "cache must be invalidated before releasing ownership");
                assertEquals(expected, rolesOutside());
                return true;
            }).when(cache).deleteKey(anyString());
            when(locks.unLock(LOCK_KEY, OWNER_TOKEN)).thenAnswer(invocation -> {
                assertTrue(txManager.completion != null, "unlock before physical transaction completion");
                assertEquals(expected, rolesOutside());
                assertTrue(held.compareAndSet(true, false), "release must use the acquired ownership once");
                return true;
            });
        }

        private void assertPending(List<Long> writtenRoles) {
            assertEquals(writtenRoles, db.queryForList(ROLE_QUERY, Long.class, USER_ID));
            assertEquals(INITIAL_ROLES, rolesOutside());
            assertTrue(held.get());
            verifyNoInteractions(cache);
        }

        private List<Long> rolesOutside() {
            return outside.queryForList(ROLE_QUERY, Long.class, USER_ID);
        }

        private void verifyAcquisitionAttempt() {
            verify(locks).acquireForWrite(LOCK_KEY, 5);
            verify(locks).generateLockValue();
            verify(locks).tryLock(LOCK_KEY, OWNER_TOKEN, 5);
            verify(locks).tryLock(LOCK_KEY, OWNER_TOKEN, 30, 5);
        }

        private void verifyReleased() {
            verifyAcquisitionAttempt();
            verify(locks).unLock(LOCK_KEY, OWNER_TOKEN);
            verifyNoMoreInteractions(locks);
            assertFalse(held.get());
        }
    }

    private static final class CompletionTrackingTransactionManager extends DataSourceTransactionManager {
        private String completion;

        private CompletionTrackingTransactionManager(DataSource source) {
            super(source);
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            super.doCommit(status);
            completion = "committed";
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            super.doRollback(status);
            completion = "rolled back";
        }
    }
}
