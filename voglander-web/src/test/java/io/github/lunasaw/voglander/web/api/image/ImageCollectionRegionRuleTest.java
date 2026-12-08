package io.github.lunasaw.voglander.web.api.image;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionRuleStore;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionRuleService;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ImageCollectionRegionRuleTest {
    private static final String BASE = "/api/v1/image-collection-region-rules";
    private static final String BODY = """
        {"taskName":"上海未来机位采集","regionCode":"310000","regionVersion":"offline-seed-v1","intervalSeconds":60}
        """;

    @Test
    void persistsWithoutCamerasAndDoesNotEnqueueAnOrdinaryTask(@TempDir Path dir) throws Exception {
        DriverManagerDataSource data = open(dir);
        JdbcTemplate jdbc = new JdbcTemplate(data);
        MockMvc app = bootstrap(data);
        assertEquals(0, count(jdbc, "tb_device"));
        int priorTasks = count(jdbc, "tb_biz_task");

        MvcResult result = app.perform(post(BASE).contentType("application/json").content(BODY)
            .header("Authorization", "Bearer admin").header("Idempotency-Key", "first"))
            .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.data.definitionState").value("ENABLED"))
            .andExpect(jsonPath("$.data.regionPath[0].code").value("310000"))
            .andExpect(jsonPath("$.data.regionPath[0].label").value("上海市"))
            .andExpect(jsonPath("$.data.ownerId").value(1)).andReturn();

        String id = JSON.parseObject(result.getResponse().getContentAsString()).getJSONObject("data").getString("ruleId");
        assertEquals(1, count(jdbc, "tb_image_collection_region_rule"));
        assertEquals(priorTasks, count(jdbc, "tb_biz_task"));
        MockMvc restarted = bootstrap(open(dir));
        restarted.perform(get(BASE + "/" + id).header("Authorization", "Bearer admin"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.ruleId").value(id));
        restarted.perform(post(BASE).contentType("application/json").content(BODY)
            .header("Authorization", "Bearer admin").header("Idempotency-Key", "first"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.ruleId").value(id));
        restarted.perform(post(BASE).contentType("application/json").content(BODY.replace("60", "90"))
            .header("Authorization", "Bearer admin").header("Idempotency-Key", "first")).andExpect(status().isConflict());
        restarted.perform(post(BASE + "/" + id + "/disable").header("Authorization", "Bearer admin"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.definitionState").value("DISABLED"))
            .andExpect(jsonPath("$.data.revision").value(1));
        restarted.perform(post(BASE + "/" + id + "/disable").header("Authorization", "Bearer admin"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.revision").value(1));
        restarted.perform(get(BASE).header("Authorization", "Bearer admin")).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.items[0].definitionState").value("DISABLED"));
        assertEquals(1, count(jdbc, "tb_image_collection_region_rule"));
    }

    @Test
    void rejectsUnknownOrUnauthorizedConfigurations(@TempDir Path dir) throws Exception {
        var db = open(dir);
        var app = bootstrap(db);
        app.perform(get(BASE)).andExpect(status().isUnauthorized());
        app.perform(get(BASE).header("Authorization", "Bearer other")).andExpect(status().isForbidden());
        app.perform(post(BASE).contentType("application/json").content(BODY)
            .header("Authorization", "Bearer inactive").header("Idempotency-Key", "inactive")).andExpect(status().isForbidden());
        app.perform(post(BASE).contentType("application/json").content(BODY.replace("310000", "999999"))
            .header("Authorization", "Bearer admin").header("Idempotency-Key", "bad-code")).andExpect(status().isBadRequest());
        app.perform(post(BASE).contentType("application/json").content(BODY.replace("offline-seed-v1", "future-v2"))
            .header("Authorization", "Bearer admin").header("Idempotency-Key", "bad-version")).andExpect(status().isConflict());
        app.perform(post(BASE).contentType("application/json").content(BODY)
            .header("Authorization", "Bearer admin")).andExpect(status().isBadRequest());
        assertEquals(0, count(new JdbcTemplate(db), "tb_image_collection_region_rule"));
    }

    @Test
    void concurrentReplayStoresOneDefinition(@TempDir Path dir) throws Exception {
        var db = open(dir);
        bootstrap(db);
        var store = new ImageCollectionRegionRuleStore(new JdbcTemplate(db));
        var service = new ImageCollectionRegionRuleService(store, new TianyanRegionCatalog(false, "", "", "", true));
        var command = new ImageCollectionRegionRuleService.CreateCommand("同期创建", "310000", "offline-seed-v1", 60);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start");
                return service.create(1, "same-key", command);
            });
            var second = pool.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start");
                return service.create(1, "same-key", command);
            });
            if (!ready.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("ready");
            start.countDown();
            assertEquals(first.get(10, TimeUnit.SECONDS).ruleId(), second.get(10, TimeUnit.SECONDS).ruleId());
            assertEquals(1, count(new JdbcTemplate(db), "tb_image_collection_region_rule"));
        } finally {
            pool.shutdownNow();
        }
    }

    private static DriverManagerDataSource open(Path dir) {
        return new DriverManagerDataSource("jdbc:sqlite:" + dir.resolve("rules.db"));
    }

    private static MockMvc bootstrap(DriverManagerDataSource source) {
        var init = new SqliteSchemaInitializer();
        ReflectionTestUtils.setField(init, "dataSource", source);
        init.initSchemaIfEmpty();
        var auth = (AuthService) Proxy.newProxyInstance(AuthService.class.getClassLoader(),
            new Class<?>[] {AuthService.class}, (proxy, method, args) -> {
                if (!"getUserByToken".equals(method.getName())) throw new UnsupportedOperationException(method.getName());
                return switch ((String) args[0]) {
                    case "admin" -> user(1, 1);
                    case "other" -> user(2, 1);
                    case "inactive" -> user(1, 0);
                    default -> null;
                };
            });
        var catalog = new TianyanRegionCatalog(false, "", "", "", true);
        var service = new ImageCollectionRegionRuleService(new ImageCollectionRegionRuleStore(new JdbcTemplate(source)), catalog);
        return MockMvcBuilders.standaloneSetup(new ImageCollectionRegionRuleController(new ImageActorResolver(auth), service)).build();
    }

    private static UserDTO user(long id, int status) {
        var user = new UserDTO();
        user.setId(id);
        user.setStatus(status);
        return user;
    }

    private static int count(JdbcTemplate db, String table) {
        return db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }
}
