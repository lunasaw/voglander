package io.github.lunasaw.voglander.web.config;

import io.github.lunasaw.voglander.manager.manager.UserManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

import java.util.concurrent.ThreadLocalRandom;

/**
 * 用户初始化器
 * 系统启动时自动创建默认管理员账户
 *
 * @author luna
 */
@Slf4j
@Component
public class UserInitializer implements CommandLineRunner {

    private static final int MAX_SQLITE_SNAPSHOT_ATTEMPTS = 6;

    @org.springframework.beans.factory.annotation.Value("${voglander.bootstrap.admin-password:}")
    private String initialPassword;

    @Autowired
    private UserManager userManager;

    @Override
    public void run(String... args) throws Exception {
        try {
            initializeWithFreshSqliteSnapshot(initialPassword);
        } catch (Exception e) {
            if (initialPassword != null && !initialPassword.isEmpty()) {
                throw new IllegalStateException("无法初始化管理员账户", e);
            }
            log.error("初始化默认管理员账户时发生错误", e);
        }
    }

    /**
     * A Spring test suite can start several cached application contexts against the same SQLite
     * file. A read-before-write bootstrap transaction may then fail with BUSY_SNAPSHOT. Retry the
     * complete transaction after rollback so the next attempt obtains a fresh WAL snapshot.
     */
    private void initializeWithFreshSqliteSnapshot(String password) {
        for (int attempt = 1; ; attempt++) {
            try {
                userManager.initializeDefaultAdmin(password);
                return;
            } catch (RuntimeException failure) {
                if (!isBusySnapshot(failure) || attempt >= MAX_SQLITE_SNAPSHOT_ATTEMPTS) {
                    throw failure;
                }
                try {
                    Thread.sleep(ThreadLocalRandom.current().nextLong(20L, 40L * attempt + 1L));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    failure.addSuppressed(interrupted);
                    throw failure;
                }
            }
        }
    }

    private boolean isBusySnapshot(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof DataAccessException && cause.getCause() != null) {
                continue;
            }
            if (cause instanceof SQLiteException sqlite
                && sqlite.getResultCode() == SQLiteErrorCode.SQLITE_BUSY_SNAPSHOT) {
                return true;
            }
        }
        return false;
    }
}
