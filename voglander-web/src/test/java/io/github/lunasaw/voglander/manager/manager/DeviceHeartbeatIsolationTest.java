package io.github.lunasaw.voglander.manager.manager;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.ApplicationContext;

import io.github.lunasaw.voglander.BaseTest;

/** #408 即使连接真实 Redis，普通测试也应沿用通用缓存配置。 */
class DeviceHeartbeatIsolationTest extends BaseTest {
    @Autowired private ApplicationContext context;

    @Test
    void sharedContextKeepsItsOwnCache() {
        assertInstanceOf(ConcurrentMapCacheManager.class, context.getBean(CacheManager.class));
        assertTrue(context.getBeansOfType(DeviceHeartbeatWindowTest.HeartbeatConfig.class).isEmpty());
    }
}
