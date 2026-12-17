package io.github.lunasaw.voglander.support;

import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import io.github.lunasaw.voglander.test.util.ServiceAvailabilityChecker;

import lombok.extern.slf4j.Slf4j;

/**
 * JUnit 5 扩展。Redis 不可用时按集成测试 profile 跳过或失败。
 *
 * 用法：@ExtendWith(RedisAvailableExtension.class)
 *
 * @author luna
 */
@Slf4j
public class RedisAvailableExtension implements BeforeAllCallback {

    @Override
    public void beforeAll(ExtensionContext context) {
        ServiceAvailabilityChecker.requireAvailable(isRedisAvailable(), "Redis 不可用");
    }

    private boolean isRedisAvailable() {
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress("127.0.0.1", 6379), 3000);
            log.info("Redis 可用 (localhost:6379)");
            return true;
        } catch (Exception e) {
            log.info("Redis 不可用 (localhost:6379)");
            return false;
        }
    }
}
