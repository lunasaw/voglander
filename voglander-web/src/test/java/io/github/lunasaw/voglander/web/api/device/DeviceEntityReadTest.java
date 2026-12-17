package io.github.lunasaw.voglander.web.api.device;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.context.WebApplicationContext;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.common.util.JwtUtils;
import io.github.lunasaw.voglander.manager.service.DeviceService;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.web.api.device.req.DeviceEntityReq;

@DirtiesContext
class DeviceEntityReadTest extends BaseTest {
    private static final String PAGE = "/pageListByEntity/1/10";
    private static final String COUNT = "/countByEntity";
    private static final LocalDateTime CREATED = LocalDateTime.of(2026, 1, 2, 3, 4, 5);

    @TempDir static Path directory;
    @Autowired private DeviceService devices;
    @Autowired private JdbcTemplate db;
    @Autowired private WebApplicationContext context;
    private MockMvc mvc;
    private String admin;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("read.db") + "?busy_timeout=10000");
        properties.add("local.sip.server.enabled", () -> false);
        properties.add("local.sip.client.enabled", () -> false);
    }

    @BeforeEach
    void seed() {
        mvc = webAppContextSetup(context).build();
        admin = JwtUtils.generateAccessToken(1L, "admin");
        for (int i = 0; i < 2; i++) {
            var device = new DeviceDO();
            device.setId(7100L + i);
            device.setDeviceId("reader-" + i);
            device.setCreateTime(CREATED.plusDays(i));
            device.setUpdateTime(CREATED.plusDays(i).plusMinutes(1));
            device.setRegisterTime(CREATED.plusDays(i).plusMinutes(2));
            device.setKeepaliveTime(CREATED.plusDays(i).plusMinutes(3));
            device.setName(i == 0 ? "" : "north door");
            device.setStatus(i);
            device.setType(i);
            device.setIp("127.0.0." + i);
            device.setServerIp("192.0.2." + i);
            device.setPort(i);
            device.setExtend(i == 0 ? "" : null);
            assertTrue(devices.save(device));
        }
    }

    @Test
    void exactPageAndCountUseEachBoundFieldIncludingZeroAndBlank() throws Exception {
        Map<String, String> fields = Map.ofEntries(
            Map.entry("id", "7100"), Map.entry("deviceId", "reader-0"),
            Map.entry("createTime", CREATED.toString()), Map.entry("updateTime", CREATED.plusMinutes(1).toString()),
            Map.entry("registerTime", CREATED.plusMinutes(2).toString()), Map.entry("keepaliveTime", CREATED.plusMinutes(3).toString()),
            Map.entry("status", "0"), Map.entry("type", "0"), Map.entry("port", "0"), Map.entry("name", ""),
            Map.entry("ip", "127.0.0.0"), Map.entry("serverIp", "192.0.2.0"), Map.entry("extend", ""));
        for (var field : fields.entrySet()) {
            assertExact("?" + field.getKey() + "=" + field.getValue(), 1);
        }
        assertExact("?name=&status=0&port=0&type=0&deviceId=reader-0", 1);
        assertExact("?name=&status=1", 0);
        assertExact("?extend=unparsed", 0);
        assertExact("?name=north", 0);
    }

    private void assertExact(String query, int count) throws Exception {
        assertEquals(count, read(COUNT + query).getIntValue("data", -1), query);
        var page = read(PAGE + query).getJSONObject("data");
        assertEquals(count, page.getIntValue("total", -1), query);
        assertEquals(count, page.getJSONArray("records").size(), query);
        if (count == 1) {
            assertEquals("reader-0", page.getJSONArray("records").getJSONObject(0).getString("deviceId"), query);
        }
    }

    @Test
    void getAndListKeepTheirOwnDtoFilters() throws Exception {
        assertEquals("reader-1", read("/get?name=north door&status=1").getJSONObject("data").getString("deviceId"));
        assertEquals("设备不存在", request("/get?name=north", admin, 200, 500).getString("msg"));
        assertEquals(1, read("/list?name=north").getJSONArray("data").size());
        assertEquals(2, read("/list?name=").getJSONArray("data").size());
        String ignored = "?createTime=" + CREATED.plusYears(1);
        assertEquals(2, read("/list" + ignored).getJSONArray("data").size());
        assertEquals(7100, read("/get" + ignored + "&id=7100").getJSONObject("data").getIntValue("id"));
        request("/get?extend=unparsed", admin, 200, 500);
        request("/list?extend=unparsed", admin, 200, 500);
    }

    @Test
    void invalidExtensionRemainsARequestErrorInBothLookupRoutes() throws Exception {
        for (String raw : List.of("0", "invalid-storage", "unparsed")) {
            var failure = assertThrows(JSONException.class,
                () -> DeviceDTO.parseExtendInfo(raw));
            var controller = new DeviceController();
            var query = new DeviceEntityReq();
            query.setExtend(raw);
            assertEquals(failure.getMessage(), assertThrows(JSONException.class, () -> controller.getByEntity(query)).getMessage());
            assertEquals(failure.getMessage(), assertThrows(JSONException.class, () -> controller.list(query)).getMessage());
            for (String path : List.of("/get", "/list")) {
                var result = request(path + "?extend=" + raw, admin, 200, 500);
                assertEquals(failure.getMessage(), result.getString("msg"));
                assertFalse(result.containsKey("data"));
            }
        }
    }

    @Test
    void pagesKeepOrderBoundsAndErrorResponses() throws Exception {
        var page = read("/pageListByEntity/2/1").getJSONObject("data");
        assertEquals(2, page.getIntValue("current"));
        assertEquals(2, page.getIntValue("total"));
        assertEquals(1, page.getIntValue("size"));
        assertEquals(2, page.getIntValue("pages"));
        assertEquals(7100, page.getJSONArray("records").getJSONObject(0).getIntValue("id"));
        assertEquals(7101, read(PAGE).getJSONObject("data").getJSONArray("records").getJSONObject(0).getIntValue("id"));
        assertTrue(read("/pageListByEntity/3/1").getJSONObject("data").getJSONArray("records").isEmpty());
        assertEquals(2, read("/pageListByEntity/1/1000").getJSONObject("data").getIntValue("total"));
        for (String suffix : List.of("0/1", "1/0", "1/1001", "bad/10", "1/10?status=bad")) {
            request("/pageListByEntity/" + suffix, admin, 200, 500);
        }
        request(COUNT + "?id=bad", admin, 200, 500);
        assertEquals(2, read("/count").getIntValue("data"));
    }

    @Test
    void readsRequireLoginAndAcceptAnActiveUserWithoutRoles() throws Exception {
        String name = "device-reader";
        db.update("INSERT INTO tb_user(username,password) VALUES (?,?)", name, UUID.randomUUID().toString());
        Long id = db.queryForObject("SELECT id FROM tb_user WHERE username=?", Long.class, name);
        String member = JwtUtils.generateAccessToken(id, name);
        for (String path : List.of("/get?id=7100", "/list", "/count", COUNT, PAGE, "/pageList/1/10")) {
            request(path, null, 401, 401);
            request(path, "invalid", 401, 401);
            assertEquals(read(path), request(path, member, 200, 0));
        }
        assertEquals(2, devices.count());
    }

    private JSONObject read(String path) throws Exception {
        return request(path, admin, 200, 0);
    }

    private JSONObject request(String path, String token, int http, int code) throws Exception {
        var request = get("/api/v1/device" + path);
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        var response = mvc.perform(request).andReturn().getResponse();
        byte[] bytes = response.getContentAsByteArray();
        var body = JSON.parseObject(bytes);
        assertEquals(http, response.getStatus(), path);
        assertEquals(code, body.getInteger("code"), path);
        return body;
    }
}
