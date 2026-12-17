package io.github.lunasaw.voglander.web.api.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;

import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.common.util.JwtUtils;
import io.github.lunasaw.voglander.manager.manager.DeviceRegistrationManager;
import io.github.lunasaw.voglander.manager.manager.OnvifDeviceManager;
import io.github.lunasaw.voglander.web.api.device.req.DeviceCreateReq;
import io.github.lunasaw.voglander.web.api.device.req.DeviceUpdateReq;

@DirtiesContext
class DeviceWriteOwnershipTest extends BaseTest {
    private static final String BASE = "/api/v1/device/";
    private static final String MANAGE = "请在 ONVIF 设备页管理该设备";
    private static final String ASSETS = "SELECT * FROM tb_device ORDER BY id";
    private static final String REGISTRATIONS = "SELECT * FROM tb_onvif_device ORDER BY id";

    @TempDir
    static Path directory;
    @Autowired
    private JdbcTemplate db;
    @Autowired
    private WebApplicationContext context;
    @MockitoSpyBean
    private DeviceRegistrationManager registrations;
    @Autowired
    private OnvifDeviceManager registry;
    @Autowired
    private PlatformTransactionManager transactions;
    private MockMvc mvc;
    private String token;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("ownership.db") + "?busy_timeout=10000");
        properties.add("local.sip.server.enabled", () -> false);
        properties.add("local.sip.client.enabled", () -> false);
    }

    @BeforeEach
    void seed() {
        mvc = webAppContextSetup(context).build();
        token = JwtUtils.generateAccessToken(1L, "admin");
        for (String id : List.of("legacy-id", "missing")) {
            db.update("INSERT INTO tb_onvif_device (id, label, server_id, endpoint) VALUES (?, ?, ?, ?)",
                id, "registered", "lab", "http://192.0.2.21/" + id);
        }
        seed(8101, "onvif-similar", 1);
        seed(8102, "onvif-legacy-id", 3);
        seed(8103, "ordinary", 1);
        seed(8104, "old-type-three", 3);
        seed(8105, "onvif-detached", 3);
    }

    @Test
    void createAllowsUnregisteredKeysAndBlocksMissingAssetsBeforeBatch() throws Exception {
        call(post(BASE + "insert"), create("onvif-missing", 1), MANAGE);
        call(post(BASE + "insertBatch"), List.of(create("free", 1), create("onvif-legacy-id", 3)), MANAGE);
        call(post(BASE + "insertBatch"), List.of(create("free", 1), create("onvif-missing", 1)), MANAGE);
        call(post(BASE + "insert"), create("onvif-new", 1), null);
        call(post(BASE + "insertBatch"), List.of(create("onvif-LEGACY-id", 3), create("free", 3)), null);
        assertType("onvif-new", 1);
        assertType("onvif-LEGACY-id", 3);
        assertType("free", 3);
    }

    @Test
    void updateChecksBothKeysBeforeRenamesOrMixedWrites() throws Exception {
        call(put(BASE + "update"), change(8102, "renamed"), MANAGE);
        call(put(BASE + "update"), change(8103, "onvif-missing"), MANAGE);
        call(put(BASE + "updateBatch"), List.of(change(8103, "normal"), change(8102, null)), MANAGE);
        call(put(BASE + "updateBatch"), List.of(change(8103, "normal"), change(8101, "onvif-missing")), MANAGE);
        call(put(BASE + "update"), change(8101, "renamed"), null);
        call(put(BASE + "updateBatch"), List.of(change(8103, "onvif-new"), change(8105, "detached")), null);
        assertEquals("renamed", key(8101));
        assertEquals("onvif-new", key(8103));
        assertEquals("detached", key(8105));
    }

    @Test
    void deleteUsesCurrentRegistrationAndKeepsOriginalMessages() throws Exception {
        call(delete(BASE + "delete/8102"), null, "请在 ONVIF 设备页移除该设备");
        call(delete(BASE + "deleteIds"), List.of(8103L, 8102L), "批次含 ONVIF 设备，请在 ONVIF 设备页移除");
        call(delete(BASE + "delete/8101"), null, null);
        call(delete(BASE + "deleteIds"), List.of(8103L, 8104L, 8105L), null);
        assertEquals(List.of(8102L), db.queryForList("SELECT id FROM tb_device WHERE id BETWEEN 8101 AND 8105", Long.class));
        db.update("DELETE FROM tb_onvif_device WHERE id = ?", "legacy-id");
        call(delete(BASE + "delete/8102"), null, null);
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tb_device WHERE id = 8102", Integer.class));
    }

    @Test
    void repeatedBatchDeleteDistinguishesMissingIdsFromEmptyInput() throws Exception {
        List<Long> ids = List.of(8103L, 8104L);
        var initial = db.queryForList(ASSETS);
        for (int attempt = 0; attempt < 3; attempt++) {
            var response = mvc.perform(delete(BASE + "deleteIds").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(JSON.toJSONBytes(attempt == 2 ? List.of() : ids)))
                .andReturn().getResponse();
            assertEquals(200, response.getStatus());
            var result = JSON.parseObject(response.getContentAsByteArray());
            assertEquals(0, result.getIntValue("code", -1));
            assertEquals(attempt != 2, result.get("data"));
            assertEquals(initial.size() - 2, db.queryForList(ASSETS).size());
        }
    }

    @Test
    void malformedStoredExtensionStillBlocksOrdinaryWrites() throws Exception {
        db.update("UPDATE tb_device SET extend = ? WHERE id = ?", "invalid-storage", 8103L);
        var before = db.queryForList(ASSETS);
        request(put(BASE + "update"), change(8103, "renamed"), 600202);
        request(put(BASE + "updateBatch"), List.of(change(8104, "other"), change(8103, "renamed")), 600202);
        request(delete(BASE + "delete/8103"), null, 600202);
        request(delete(BASE + "deleteIds"), List.of(8104L, 8103L), 600202);
        assertEquals(before, db.queryForList(ASSETS));
    }

    @Test
    void registrationCommittedAfterPrecheckBlocksWholeDelete() throws Exception {
        // 退出测试回滚事务，令登记和 HTTP 请求分别使用自己的连接与提交边界。
        TestTransaction.end();
        seed(8200, "ordinary-side", 1);
        var worker = Executors.newSingleThreadExecutor();
        var asset = new CompletableFuture<Long>();
        var release = new CountDownLatch(1);
        var commit = worker.submit(() -> new TransactionTemplate(transactions).execute(status -> {
            var camera = registry.save(null, "camera", "lab", "http://192.0.2.22/service");
            asset.complete(db.queryForObject("SELECT id FROM tb_device WHERE device_id = ?",
                Long.class, "onvif-" + camera.id()));
            try {
                if (!release.await(15, TimeUnit.SECONDS)) {
                    throw new AssertionError("未等到删除预检");
                }
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(failure);
            }
            return camera.id();
        }));
        try {
            long id = asset.get(15, TimeUnit.SECONDS);
            doAnswer(invocation -> {
                boolean managed = (boolean) invocation.callRealMethod();
                assertFalse(managed);
                release.countDown();
                String camera = commit.get(15, TimeUnit.SECONDS);
                assertEquals("onvif-" + camera, key(id));
                return managed;
            }).when(registrations).containsRegisteredAsset(anyList());
            assertEquals("批次含 ONVIF 设备，请在 ONVIF 设备页移除",
                request(delete(BASE + "deleteIds"), List.of(8200L, id), 409));
            String camera = commit.get(15, TimeUnit.SECONDS);
            assertEquals("ordinary-side", key(8200L));
            assertEquals("onvif-" + camera, key(id));
            assertEquals(camera, registry.get(camera).id());
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    void missingAssetRegisteredAfterPrecheckOverridesMalformedExtension() throws Exception {
        db.update("UPDATE tb_device SET extend = ? WHERE id = ?", "invalid-storage", 8103L);
        var before = db.queryForList(ASSETS);
        doAnswer(invocation -> {
            boolean managed = (boolean) invocation.callRealMethod();
            assertFalse(managed);
            db.update("INSERT INTO tb_onvif_device (id, label, server_id, endpoint) VALUES (?, ?, ?, ?)",
                "late", "registered", "lab", "http://192.0.2.23/service");
            return managed;
        }).when(registrations).containsRegisteredWrite(anyList());
        assertEquals(MANAGE, request(put(BASE + "updateBatch"),
            List.of(change(8103, "edited"), change(8101, "onvif-late")), 409));
        assertEquals(before, db.queryForList(ASSETS));
        assertEquals("late", registry.get("late").id());
    }

    private void call(MockHttpServletRequestBuilder request, Object body, String rejection) throws Exception {
        var assets = db.queryForList(ASSETS);
        var registrations = db.queryForList(REGISTRATIONS);
        String message = request(request, body, rejection == null ? 0 : 409);
        if (rejection != null) {
            assertEquals(rejection, message);
            assertEquals(assets, db.queryForList(ASSETS));
        }
        assertEquals(registrations, db.queryForList(REGISTRATIONS));
    }

    private String request(MockHttpServletRequestBuilder request, Object body, int expected) throws Exception {
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(JSON.toJSONBytes(body));
        }
        var response = mvc.perform(request.header("Authorization", "Bearer " + token)).andReturn().getResponse();
        assertEquals(200, response.getStatus());
        var result = JSON.parseObject(response.getContentAsByteArray());
        assertEquals(expected, result.getIntValue("code", -1));
        return result.getString("msg");
    }

    private void seed(long id, String key, int type) {
        db.update("INSERT INTO tb_device (id, device_id, type, ip, port, server_ip) VALUES (?, ?, ?, ?, ?, ?)",
            id, key, type, "192.0.2.3", 8080, "lab");
    }

    private String key(long id) {
        return db.queryForObject("SELECT device_id FROM tb_device WHERE id = ?", String.class, id);
    }

    private void assertType(String key, int type) {
        assertEquals(type, db.queryForObject("SELECT type FROM tb_device WHERE device_id = ?", Integer.class, key));
    }

    private static DeviceCreateReq create(String key, int type) {
        DeviceCreateReq request = new DeviceCreateReq();
        request.setDeviceId(key);
        request.setType(type);
        request.setIp("192.0.2.8");
        request.setPort(8080);
        request.setServerIp("lab");
        return request;
    }

    private static DeviceUpdateReq change(long id, String key) {
        DeviceUpdateReq request = new DeviceUpdateReq();
        request.setId(id);
        request.setDeviceId(key);
        request.setType(1);
        request.setName("edited");
        return request;
    }
}
