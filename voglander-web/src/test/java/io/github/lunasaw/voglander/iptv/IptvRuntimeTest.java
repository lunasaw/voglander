package io.github.lunasaw.voglander.iptv;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.voglander.common.constant.CacheConstants;
import io.github.lunasaw.voglander.common.util.JwtUtils;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Category;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Channel;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.CodeName;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Feed;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Logo;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Dimension;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Mode;
import io.github.lunasaw.voglander.manager.manager.iptv.IptvCatalogManager;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.service.iptv.IptvSyncService;
import io.github.lunasaw.voglander.service.iptv.IptvSyncService.Status;
import io.github.lunasaw.voglander.web.ApplicationWeb;
import io.github.lunasaw.voglander.web.api.task.req.BusinessTaskControlReq;
import io.github.lunasaw.voglander.web.api.task.req.BusinessTaskPageReq;
import io.github.lunasaw.voglander.web.api.task.req.BusinessTaskRetryReq;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Explicit acceptance on an empty disposable application schema and a dedicated Redis database. */
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@ContextConfiguration(initializers = IptvRuntimeTest.RealCache.class)
@SpringBootTest(classes = ApplicationWeb.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"server.address=127.0.0.1", "local.sip.server.enabled=false", "local.sip.client.enabled=false",
        "sip.enable=false", "sse.type=local", "spring.cache.type=redis", "voglander.test.mock-redis=false",
        "iptv.api.enable=true", "iptv.api.sync-cron=0 0 0 31 2 ?", "iptv.api.retry-delay-ms=25",
        "voglander.task.enabled=true", "voglander.task.runtime-enabled=true", "voglander.task.poll-ms=250"})
class IptvRuntimeTest {
    private static final Set<String> ENDPOINTS = Set.of("channels", "categories", "countries", "languages", "feeds", "logos");
    private static final ConcurrentHashMap<String, AtomicInteger> CALLS = new ConcurrentHashMap<>();
    @TempDir static Path directory;
    private static HttpServer upstream;
    private static volatile int revision;
    private static volatile CountDownLatch release = new CountDownLatch(1);
    @LocalServerPort private int port;
    @Autowired private JdbcTemplate db;
    @Autowired private RedisLockUtil locks;
    @Autowired private StringRedisTemplate redis;
    @Autowired private IptvSyncService sync;
    @Autowired private IptvCatalogManager catalog;
    private final HttpClient client = HttpClient.newHttpClient();
    private String token;
    private boolean seeded;

    // ApplicationWeb's package scan also finds CacheTestConfig on the test classpath.
    // Prefer the production Redis manager only in this context, leaving other suites untouched.
    static class RealCache implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext context) {
            context.addBeanFactoryPostProcessor(factory -> {
                if (factory.containsBeanDefinition("cacheManager") && factory.containsBeanDefinition("redisCacheManager")) {
                    var fallback = factory.getBeanDefinition("cacheManager");
                    if ("cacheTestConfig".equals(fallback.getFactoryBeanName())) {
                        fallback.setPrimary(false);
                    }
                }
            });
        }
    }

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry registry) throws IOException {
        if (!Boolean.getBoolean("iptv.test.external-database")) {
            registry.add("spring.datasource.dynamic.datasource.master.url",
                () -> "jdbc:sqlite:" + directory.resolve("runtime.db") + "?busy_timeout=10000");
        }
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", IptvRuntimeTest::respond);
        upstream.start();
        registry.add("iptv.api.base-url", () -> "http://127.0.0.1:" + upstream.getAddress().getPort() + "/api");
    }

    @AfterAll
    static void close() {
        release.countDown();
        if (upstream != null) {
            upstream.stop(0);
        }
    }

    @AfterEach
    void cleanFixture() {
        if (!seeded) {
            return;
        }
        release.countDown();
        await().atMost(Duration.ofSeconds(30)).until(() -> count(
            "SELECT COUNT(*) FROM tb_iptv_sync_log WHERE status='RUNNING'") == 0);
        revoke();
        db.update("DELETE FROM tb_menu WHERE menu_code IN ('iptvView','iptvSync')");
        var tasks = db.queryForList("SELECT task_id FROM tb_iptv_sync_log", String.class);
        for (String id : tasks) {
            try (var cursor = redis.scan(ScanOptions.scanOptions()
                .match(CacheConstants.IPTV_CATALOG + "::" + id + ":*").count(100).build())) {
                cursor.forEachRemaining(redis::delete);
            }
            db.update("DELETE FROM tb_biz_task_event WHERE task_id=?", id);
            db.update("DELETE FROM tb_biz_task_execution WHERE task_id=?", id);
            db.update("DELETE FROM tb_biz_task WHERE task_id=? AND task_type='IPTV_SYNC'", id);
            db.update("DELETE FROM tb_iptv_sync_log WHERE task_id=?", id);
        }
        db.update("DELETE FROM tb_iptv_channel_category WHERE channel_id LIKE 'item%' AND category_id='test'");
        db.update("DELETE FROM tb_iptv_channel_language WHERE channel_id LIKE 'item%' AND language_code='eng'");
        db.update("DELETE FROM tb_iptv_channel WHERE channel_id LIKE 'item%' AND country_code='US'");
        db.update("DELETE FROM tb_iptv_category WHERE category_id='test'");
        db.update("DELETE FROM tb_iptv_language WHERE language_code='eng'");
        db.update("DELETE FROM tb_iptv_country WHERE country_code='US'");
        assertThat(count("SELECT COUNT(*) FROM tb_iptv_sync_log")).isZero();
        assertThat(catalog.totals().channelCount()).isZero();
    }

    @Test
    void usesOwnedLocksWithBoundedWaitAndRestoresInterrupts() throws Exception {
        String key = "iptv-lock-it:" + UUID.randomUUID();
        String first = locks.generateLockValue();
        String second = locks.generateLockValue();
        assertThat(locks.tryLock(key, first, 10, 1)).isTrue();
        try {
            assertThat(locks.tryLock(key, second, 5, 1)).isFalse();
            AtomicBoolean interrupted = new AtomicBoolean();
            Thread waiter = new Thread(() -> {
                boolean acquired = locks.tryLock(key, second, 5, 5);
                interrupted.set(!acquired && Thread.currentThread().isInterrupted());
            });
            waiter.start();
            await().atMost(Duration.ofSeconds(3)).until(() -> waiter.getState() == Thread.State.TIMED_WAITING);
            waiter.interrupt();
            waiter.join(3000);
            assertThat(interrupted).isTrue();
        } finally {
            assertThat(locks.unLock(key, first)).isTrue();
        }
        assertThat(locks.tryLock(key, first, 1, 1)).isTrue();
        assertThat(locks.tryLock(key, second, 5, 3)).isTrue();
        try {
            assertThat(locks.unLock(key, first)).isFalse();
        } finally {
            assertThat(locks.unLock(key, second)).isTrue();
        }
    }

    @Test
    void exercisesRealDispatcherHttpCacheRollbackAndRecovery() throws Exception {
        var totals = catalog.totals();
        assertThat(totals.channelCount() + totals.categoryCount() + totals.languageCount() + totals.countryCount())
            .as("use a disposable schema").isZero();
        assertThat(count("SELECT COUNT(*) FROM tb_iptv_channel_category")).isZero();
        assertThat(count("SELECT COUNT(*) FROM tb_iptv_channel_language")).isZero();
        assertThat(count("SELECT COUNT(*) FROM tb_iptv_sync_log")).isZero();
        token = JwtUtils.generateAccessToken(1L, "admin");
        assertThat(count("SELECT COUNT(*) FROM tb_menu WHERE menu_code IN ('iptvView','iptvSync') "
            + "OR permission IN ('iptv:view','iptv:sync')")).isZero();
        assertDenied();
        db.update("INSERT INTO tb_menu(menu_code,menu_name,menu_type,permission) VALUES "
            + "('iptvView','IPTV query',3,'iptv:view'),('iptvSync','IPTV sync',3,'iptv:sync')");
        seeded = true;
        assertThat(db.update("""
            INSERT INTO tb_role_menu(role_id,menu_id)
            SELECT ur.role_id, m.id
            FROM tb_user_role ur
            JOIN tb_user u ON u.id=ur.user_id AND u.status=1
            JOIN tb_role r ON r.id=ur.role_id AND r.status=1
            CROSS JOIN tb_menu m
            WHERE ur.user_id=1 AND ur.role_id=1 AND m.menu_type=3 AND m.status=1
            AND NOT EXISTS (SELECT 1 FROM tb_user_role a WHERE a.role_id=ur.role_id AND a.user_id<>1)
            AND ((m.menu_code='iptvView' AND m.permission='iptv:view')
              OR (m.menu_code='iptvSync' AND m.permission='iptv:sync'))
            """)).isEqualTo(2);
        long full = trigger("full");
        try {
            await().atMost(Duration.ofSeconds(10)).until(() -> CALLS.containsKey("channels"));
            assertThat(latest().getString("status")).isEqualTo("RUNNING");
            assertThat(latest()).containsEntry("endTime", null);
            assertThat(call("/iptv/sync/trigger?mode=incremental", true)).containsEntry("code", 500)
                .containsEntry("msg", "同步任务正在执行中").containsEntry("data", null);
            assertThat(sync.scheduled(Mode.FULL, LocalDateTime.of(2026, 1, 1, 2, 0)).status()).isEqualTo(Status.BUSY);
            assertThat(count("SELECT COUNT(*) FROM tb_biz_task WHERE task_type='IPTV_SYNC'")).isEqualTo(1);
        } finally {
            release.countDown();
        }
        var done = terminal(full, "SUCCESS");
        assertThat(done.getIntValue("addedCount")).isEqualTo(1004);
        assertThat(done.getJSONArray("syncDetails")).hasSize(6);
        assertThat(CALLS.keySet()).isEqualTo(ENDPOINTS);
        assertThat(catalog.totals().channelCount()).isEqualTo(1001);
        var channel = catalog.byChannelId("item1");
        assertThat(catalog.byId(channel.id())).isEqualTo(channel);
        assertThat(catalog.list(Dimension.CATEGORY).get(0).name()).isEqualTo("Original");
        checkCache(full, channel.id());
        var query = call("/iptv/channel/page?page=3&size=50&language=en&category=test&country=US&name=%25_%27", false);
        assertThat(query.getJSONObject("data").getJSONArray("items")).hasSize(50);
        assertThat(query.getJSONObject("data").getIntValue("total")).isEqualTo(1001);
        var constraints = call("/api/v1/business-tasks/constraints", false);
        assertThat(constraints.getIntValue("code")).isZero();
        assertThat(constraints.toJSONString()).doesNotContain("IPTV_SYNC");
        var taskId = db.queryForObject("SELECT task_id FROM tb_iptv_sync_log WHERE id=?", String.class, full);
        String executionId = db.queryForObject("SELECT execution_id FROM tb_iptv_sync_log WHERE id=?", String.class, full);
        String path = "/api/v1/business-tasks/" + taskId;
        assertHidden(path, null, taskId);
        assertHidden("/api/v1/business-task-executions/" + executionId, null, executionId);
        var control = new BusinessTaskControlReq();
        control.setExpectedVersion(0);
        assertHidden(path + ":cancel", control, taskId);
        var retry = new BusinessTaskRetryReq();
        retry.setExpectedVersion(0);
        retry.setExecutionId(executionId);
        retry.setIdempotencyKey(UUID.randomUUID().toString());
        assertHidden(path + ":retry", retry, taskId);
        assertThat(call("/api/v1/business-tasks/getPage", true).toJSONString()).doesNotContain(taskId);
        for (String filter : List.of("IPTV_SYNC", "iptv_sync", " Iptv_SyNc ", " IPTV_SYNC ")) {
            var request = new BusinessTaskPageReq();
            request.setTaskType(filter);
            String raw = send("/api/v1/business-tasks/getPage", true, request, 200);
            assertThat(raw).doesNotContain(taskId, executionId);
            var response = JSON.parseObject(raw);
            assertThat(response.getInteger("code")).isZero();
            assertThat(response.getJSONObject("data").getLong("total")).isZero();
            assertThat(response.getJSONObject("data").getJSONArray("items")).isEmpty();
        }
        assertThat(count("SELECT COUNT(*) FROM tb_biz_task WHERE task_type='IPTV_SYNC'")).isEqualTo(1);
        revision = 1;
        var delta = terminal(trigger("incremental"), "SUCCESS");
        assertThat(delta.getIntValue("updatedCount")).isEqualTo(201);
        assertThat(catalog.byChannelId("item1").name()).startsWith("Changed");
        assertThat(catalog.byId(channel.id()).name()).startsWith("Changed");
        assertThat(catalog.list(Dimension.CATEGORY).get(0).name()).isEqualTo("Changed");
        var repeated = terminal(trigger("incremental"), "SUCCESS");
        assertThat(repeated.getIntValue("skippedCount")).isEqualTo(1004);
        assertThat(repeated.getIntValue("addedCount") + repeated.getIntValue("updatedCount")).isZero();
        assertThat(count("SELECT revision FROM tb_iptv_sync_log WHERE id=?", repeated.getLongValue("id"))).isZero();
        var before = catalog.byId(channel.id());
        checkCache(delta.getLongValue("id"), channel.id());
        revision = 2;
        db.execute("CREATE UNIQUE INDEX idx_iptv_test_name ON tb_iptv_channel(name)");
        try {
            var rolledBack = terminal(trigger("full"), "FAILED");
            assertThat(detail(rolledBack, "channels").getString("status")).isEqualTo("FAILED");
            assertThat(detail(rolledBack, "channels").getIntValue("addedCount")).isZero();
            assertThat(rolledBack.toJSONString()).doesNotContain("SQL", "Exception", "idx_iptv_test_name");
            assertThat(catalog.totals().channelCount()).isEqualTo(1001);
            assertThat(catalog.byId(channel.id())).isEqualTo(before);
            assertThat(catalog.byChannelId("item1")).isEqualTo(before);
            assertThat(count("SELECT COUNT(*) FROM tb_iptv_channel_language")).isEqualTo(1001);
            assertThat(catalog.list(Dimension.CATEGORY).get(0).name()).isEqualTo("After rollback");
        } finally {
            try (var connection = db.getDataSource().getConnection()) {
                boolean mysql = "MySQL".equals(connection.getMetaData().getDatabaseProductName());
                db.execute("DROP INDEX idx_iptv_test_name" + (mysql ? " ON tb_iptv_channel" : ""));
            }
        }
        revision = 3;
        var partial = terminal(trigger("full"), "FAILED");
        assertThat(detail(partial, "feeds").getIntValue("retries")).isEqualTo(3);
        assertThat(detail(partial, "channels").getString("status")).isEqualTo("FAILED");
        assertThat(detail(partial, "languages").getString("status")).isEqualTo("SUCCESS");
        assertThat(catalog.byId(channel.id())).isEqualTo(before);
        revision = 4;
        var rejected = terminal(trigger("full"), "FAILED");
        assertThat(count("SELECT revision FROM tb_iptv_sync_log WHERE id=?", rejected.getLongValue("id"))).isZero();
        assertThat(rejected.getJSONArray("syncDetails").toList(JSONObject.class)).allSatisfy(item -> {
            assertThat(item.getString("status")).isEqualTo("FAILED");
            assertThat(item.getIntValue("retries")).isZero();
        });
        assertThat(catalog.byId(channel.id())).isEqualTo(before);
        revision = 5;
        release = new CountDownLatch(1);
        var slot = LocalDateTime.of(2026, 2, 1, 2, 0);
        var cron = sync.scheduled(Mode.FULL, slot);
        try {
            assertThat(cron.status()).isEqualTo(Status.ACCEPTED);
            assertThat(call("/iptv/sync/trigger?mode=full", true)).containsEntry("msg", "同步任务正在执行中");
        } finally {
            release.countDown();
        }
        assertThat(terminal(cron.logId(), "SUCCESS").getString("triggerType")).isEqualTo("SCHEDULED");
        assertThat(sync.scheduled(Mode.FULL, slot).status()).isEqualTo(Status.BUSY);
        assertThat(catalog.totals().channelCount()).isEqualTo(3);
        assertThat(catalog.byId(channel.id())).isNull();
        assertThat(catalog.byChannelId("item700")).isNull();
        assertThat(count("SELECT COUNT(*) FROM tb_iptv_sync_log WHERE active_slot IS NOT NULL")).isZero();
        assertThat(count("SELECT COUNT(*) FROM tb_biz_task WHERE task_type='IPTV_SYNC'")).isEqualTo(7);
        assertThat(count("SELECT COUNT(*) FROM tb_biz_task WHERE task_type='IPTV_SYNC' AND state='FAILED'")).isEqualTo(3);
        assertThat(revoke()).isEqualTo(2);
        assertDenied();
        assertThat(count("SELECT COUNT(*) FROM tb_iptv_sync_log")).isEqualTo(7);
        assertThat(count("SELECT COUNT(*) FROM tb_biz_task WHERE task_type='IPTV_SYNC'")).isEqualTo(7);
    }

    private void assertDenied() throws Exception {
        for (String route : List.of("/iptv/statistics", "/iptv/sync/log/page", "/iptv/sync/trigger?mode=full")) {
            String body = send(route, route.contains("trigger"), null, 403);
            assertThat(JSON.parseObject(body).getIntValue("code")).isEqualTo(403);
        }
    }

    private int revoke() {
        return db.update("""
            DELETE FROM tb_role_menu WHERE role_id=1 AND menu_id IN (
                SELECT id FROM tb_menu WHERE menu_type=3
                AND ((menu_code='iptvView' AND permission='iptv:view')
                  OR (menu_code='iptvSync' AND permission='iptv:sync')))
            """);
    }

    private void checkCache(long id, Long localId) {
        var version = db.queryForMap("SELECT task_id,revision FROM tb_iptv_sync_log WHERE id=?", id);
        String prefix = CacheConstants.IPTV_CATALOG + "::" + version.get("task_id") + ":" + version.get("revision");
        for (String key : List.of(":id:" + localId, ":channel:item1", ":list:CATEGORY")) {
            assertThat(redis.getExpire(prefix + key)).isBetween(3500L, 3600L);
        }
    }

    private long trigger(String mode) throws Exception {
        var result = call("/iptv/sync/trigger?mode=" + mode, true);
        assertThat(result).containsEntry("code", 0);
        return result.getJSONObject("data").getLongValue("syncLogId");
    }

    private JSONObject terminal(long id, String status) throws Exception {
        await().atMost(Duration.ofSeconds(30)).until(() -> count("SELECT COUNT(*) FROM tb_iptv_sync_log l "
            + "JOIN tb_biz_task t ON t.task_id=l.task_id WHERE l.id=? AND l.status <> 'RUNNING' "
            + "AND t.state IN ('FAILED','COMPLETED')", id) == 1);
        var row = latest();
        assertThat(row.getLongValue("id")).isEqualTo(id);
        assertThat(row.getString("status")).isEqualTo(status);
        assertThat(row.getLongValue("endTime")).isGreaterThanOrEqualTo(row.getLongValue("startTime"));
        assertThat(row.toJSONString()).doesNotContain("127.0.0.1", "secret", "Bearer");
        return row;
    }

    private JSONObject latest() throws Exception {
        return call("/iptv/sync/log/page?size=1", false).getJSONObject("data").getJSONArray("items").getJSONObject(0);
    }

    private JSONObject detail(JSONObject log, String endpoint) {
        return log.getJSONArray("syncDetails").toList(JSONObject.class).stream()
            .filter(item -> endpoint.equals(item.getString("endpoint"))).findFirst().orElseThrow();
    }

    private long count(String sql, Object... args) {
        return db.queryForObject(sql, Long.class, args);
    }

    private JSONObject call(String path, boolean post) throws Exception {
        return JSON.parseObject(send(path, post, null, 200));
    }

    private void assertHidden(String path, Object payload, String id) throws Exception {
        String hidden = send(path, payload != null, payload, 404);
        String missing = send(path.replace(id, "absent-" + UUID.randomUUID()), payload != null, payload, 404);
        assertThat(hidden).isEqualTo(missing).doesNotContain(id, "IPTV_SYNC");
    }

    private String send(String path, boolean post, Object payload, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Authorization", "Bearer " + token).timeout(Duration.ofSeconds(15));
        if (payload != null) {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(JSON.toJSONBytes(payload)));
        } else if (post) {
            request.POST(HttpRequest.BodyPublishers.noBody());
        }
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(path).isEqualTo(status);
        return response.body();
    }

    private static void respond(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String endpoint = path.replaceFirst("^/api/", "").replaceFirst("\\.json$", "");
        CALLS.computeIfAbsent(endpoint, ignored -> new AtomicInteger()).incrementAndGet();
        int version = revision;
        try (exchange) {
            if ("channels".equals(endpoint)) {
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) {
                        throw new IOException("test barrier timed out");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
            int code = version == 4 ? 403 : version == 3 && "feeds".equals(endpoint) ? 503 : 200;
            byte[] payload = code == 200 ? JSON.toJSONBytes(metadata(endpoint, version)) : "secret".getBytes();
            exchange.sendResponseHeaders(code, payload.length);
            exchange.getResponseBody().write(payload);
        }
    }

    private static List<?> metadata(String endpoint, int version) {
        int count = version == 5 ? 3 : 1001;
        return switch (endpoint) {
            case "channels" -> IntStream.range(0, count).mapToObj(i -> {
                int key = version == 2 && i == 999 ? 450 : i;
                String name = (key < 200 && version > 0 ? "Changed" : "Original") + "%_'" + key;
                return new Channel("item" + i, name, "US", List.of("test"), null, null);
            }).toList();
            case "categories" -> List.of(new Category("test",
                version == 0 ? "Original" : version == 2 ? "After rollback" : "Changed"));
            case "feeds" -> IntStream.range(0, count).mapToObj(i -> new Feed("item" + i, List.of("eng"))).toList();
            case "logos" -> List.of(new Logo("item1", true, "https://example.invalid/image"));
            case "countries" -> List.of(new CodeName("US", "美国"));
            case "languages" -> List.of(new CodeName("eng", "英语"));
            default -> throw new IllegalArgumentException("Unexpected metadata endpoint");
        };
    }
}
