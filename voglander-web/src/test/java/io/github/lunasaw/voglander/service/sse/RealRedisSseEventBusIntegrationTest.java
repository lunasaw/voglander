package io.github.lunasaw.voglander.service.sse;

import io.github.lunasaw.voglander.test.util.ServiceAvailabilityChecker;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitterTestCapture;

class RealRedisSseEventBusIntegrationTest {

    private LettuceConnectionFactory firstFactory;
    private LettuceConnectionFactory secondFactory;
    private RedisBackedSseEventBus firstBus;
    private RedisBackedSseEventBus secondBus;

    @BeforeEach
    void setUp() {
        firstFactory = connectionFactory();
        secondFactory = connectionFactory();
        boolean available;
        try (var connection = firstFactory.getConnection()) {
            available = "PONG".equalsIgnoreCase(connection.ping());
        } catch (Exception e) {
            available = false;
        }
        ServiceAvailabilityChecker.requireAvailable(available, "跨节点 SSE 测试所需的 Redis 不可用");

        String channel = "sse:broadcast:test:" + UUID.randomUUID();
        firstBus = redisBus(firstFactory, channel);
        secondBus = redisBus(secondFactory, channel);
        firstBus.afterPropertiesSet();
        secondBus.afterPropertiesSet();
    }

    @AfterEach
    void tearDown() {
        if (firstBus != null) firstBus.destroy();
        if (secondBus != null) secondBus.destroy();
        if (firstFactory != null) firstFactory.destroy();
        if (secondFactory != null) secondFactory.destroy();
    }

    @Test
    void realRedisDeliversAllMatchingTopicsLocallyAndRemotelyOnce() {
        SseEmitterTestCapture local = register(firstBus, "local-user");
        SseEmitterTestCapture remote = register(secondBus, "remote-user");

        firstBus.publish(taskEvent("IMAGE_COLLECTION", "allowed-real-redis"));

        await().atMost(Duration.ofSeconds(3))
            .until(() -> remote.dump().contains("allowed-real-redis"));
        assertEquals(1, occurrences(local.dump(), "allowed-real-redis"));
        assertEquals(1, occurrences(remote.dump(), "allowed-real-redis"));

        firstBus.publish(taskEvent("DATA_EXPORT", "export-real-redis"));
        await().atMost(Duration.ofSeconds(3))
            .until(() -> remote.dump().contains("export-real-redis"));
        assertEquals(1, occurrences(local.dump(), "export-real-redis"));
        assertEquals(1, occurrences(remote.dump(), "export-real-redis"));
    }

    private LettuceConnectionFactory connectionFactory() {
        RedisStandaloneConfiguration configuration = new RedisStandaloneConfiguration("127.0.0.1", 6379);
        configuration.setDatabase(15);
        LettuceConnectionFactory factory = new LettuceConnectionFactory(configuration);
        factory.afterPropertiesSet();
        return factory;
    }

    private RedisBackedSseEventBus redisBus(LettuceConnectionFactory factory, String channel) {
        RedisBackedSseEventBus bus = new RedisBackedSseEventBus(new SseDeliveryAuthorizer(), channel);
        ReflectionTestUtils.setField(bus, "redisConnectionFactory", factory);
        ReflectionTestUtils.setField(bus, "stringRedisTemplate", new StringRedisTemplate(factory));
        return bus;
    }

    private SseEmitterTestCapture register(RedisBackedSseEventBus bus, String userId) {
        SseSubscriptionContext context = SseSubscriptionContext.authorized(userId,
            Collections.singleton("business.task"));
        SseEmitter emitter = bus.register(context);
        SseEmitterTestCapture capture = new SseEmitterTestCapture();
        capture.attach(emitter);
        return capture;
    }

    private SseEvent taskEvent(String taskType, String marker) {
        return new SseEvent("business.task.state", Map.of("taskType", taskType, "marker", marker));
    }

    private int occurrences(String value, String marker) {
        int count = 0;
        int offset = 0;
        while ((offset = value.indexOf(marker, offset)) >= 0) {
            count++;
            offset += marker.length();
        }
        return count;
    }
}
