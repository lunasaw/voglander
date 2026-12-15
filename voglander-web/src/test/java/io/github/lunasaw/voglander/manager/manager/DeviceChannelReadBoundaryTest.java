package io.github.lunasaw.voglander.manager.manager;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.luna.common.exception.BaseException;
import org.springframework.beans.BeanWrapperImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.util.JwtUtils;
import io.github.lunasaw.voglander.repository.entity.DeviceChannelDO;
import io.github.lunasaw.voglander.repository.mapper.DeviceChannelMapper;

@DirtiesContext
class DeviceChannelReadBoundaryTest extends BaseAsyncTest {
    @TempDir static Path directory;
    @Autowired DeviceChannelManager channels;
    @Autowired DeviceChannelMapper mapper;
    @Autowired DeviceConfigManager configs;
    @Autowired JdbcTemplate db;
    @Autowired TestRestTemplate client;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("channel.db") + "?busy_timeout=10000");
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("local.sip.server.enabled", () -> false);
        properties.add("local.sip.client.enabled", () -> false);
    }

    @BeforeEach
    void isolateRows() throws Exception {
        String file = db.queryForObject("SELECT file FROM pragma_database_list WHERE name='main'", String.class);
        assertTrue(Files.isSameFile(directory.resolve("channel.db"), Path.of(file)));
        db.update("DELETE FROM tb_device_channel");
    }

    private DeviceChannelDO insert(int index) {
        var row = new DeviceChannelDO();
        var time = LocalDateTime.of(2025, 1, 2, 3, 4, index);
        row.setCreateTime(time);
        row.setUpdateTime(time.plusMinutes(1));
        row.setLastSeenTime(time.plusMinutes(2));
        row.setDeviceId("device-" + index);
        row.setChannelId("channel-" + index);
        row.setName(index == 0 ? "" : "other");
        row.setExtend(index == 0 ? "" : "null");
        row.setStatus(index);
        row.setStatusSource(index == 0 ? "" : "CATALOG");
        row.setMissingCount(index);
        assertEquals(1, mapper.insert(row));
        return row;
    }

    @Test
    void exactPredicatesIncludeZeroBlankAndTimes() {
        insert(1);
        var row = insert(0);
        var expected = channels.getDeviceChannelDTOById(row.getId());
        assertEquals(2, channels.listDeviceChannelDTO(null).size());
        assertEquals(2, channels.listDeviceChannelDTO(new DeviceChannelDO()).size());
        assertNotNull(channels.getDeviceChannelDTOByEntity(null));
        var source = new BeanWrapperImpl(row);
        for (String field : List.of("id", "createTime", "updateTime", "deviceId", "channelId",
                "name", "extend", "status", "lastSeenTime", "statusSource", "missingCount")) {
            var filter = new DeviceChannelDO();
            new BeanWrapperImpl(filter).setPropertyValue(field, source.getPropertyValue(field));
            assertEquals(List.of(expected), channels.listDeviceChannelDTO(filter), field);
            assertEquals(expected, channels.getDeviceChannelDTOByEntity(filter), field);
        }
        assertEquals(expected, channels.getDeviceChannelDTOByEntity(row));
        row.setName("unmatched");
        assertNull(channels.getDeviceChannelDTOByEntity(row));
        assertTrue(channels.listDeviceChannelDTO(row).isEmpty());
    }

    @Test
    void pageAndBusinessKeyKeepOriginalSemantics() {
        var first = insert(0);
        insert(1);
        var query = new QueryWrapper<DeviceChannelDO>();
        query.lambda().orderByDesc(DeviceChannelDO::getId);
        var page = channels.pageQuery(2, 1, query);
        assertEquals(2, page.getCurrent());
        assertEquals(1, page.getSize());
        assertEquals(2, page.getTotal());
        assertEquals(2, page.getPages());
        assertEquals(List.of(channels.getDtoByDeviceId("device-0", "channel-0")), page.getRecords());
        assertEquals(first.getId(), page.getRecords().get(0).getId());
        assertTrue(channels.pageQuery(3, 1, query).getRecords().isEmpty());
        assertNull(channels.getDtoByDeviceId("device-1", "channel-0"));
        assertThrows(IllegalArgumentException.class, () -> channels.getDtoByDeviceId(" ", "channel-0"));
        assertThrows(ServiceException.class, () -> channels.deleteDeviceChannel("device-1", "channel-0"));
        assertEquals(2, channels.listDeviceChannelDTO(null).size());
    }

    @Test
    void configUsesBothKeysAndFallsBackOnlyWhenMissing() {
        db.update("INSERT INTO tb_device_config(device_id,config_key,config_value) VALUES (?,?,?)", 910029, "mode", "");
        assertEquals("", configs.getByValue("910029", "mode", "fallback"));
        assertEquals("fallback", configs.getByValue("910028", "mode", "fallback"));
        assertNull(configs.getByValue("910029", "missing", null));
        assertThrows(BaseException.class, () -> configs.getByValue(null, "mode", null));
        assertThrows(BaseException.class, () -> configs.getByValue("910029", null, null));
    }

    @Test
    void authenticatedGetUsesManagerAndRejectsAnonymous() {
        var row = insert(0);
        String path = "/api/v1/deviceChannel/get/" + row.getId();
        var anonymous = client.getForEntity(path, JsonNode.class);
        assertEquals(HttpStatus.UNAUTHORIZED, anonymous.getStatusCode());
        assertEquals(401, anonymous.getBody().path("code").asInt());
        var headers = new HttpHeaders();
        headers.setBearerAuth(JwtUtils.generateAccessToken(1L, "admin"));
        var request = new HttpEntity<Void>(headers);
        var response = client.exchange(path, HttpMethod.GET, request, JsonNode.class);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        var body = response.getBody();
        assertEquals(0, body.required("code").intValue());
        var data = body.required("data");
        assertTrue(data.required("id").isIntegralNumber());
        assertEquals(row.getId().longValue(), data.get("id").longValue());
        assertEquals(row.getChannelId(), data.required("channelId").textValue());
        assertTrue(data.required("createTime").isIntegralNumber());
        // 此路由校验登录态，没有额外菜单权限要求。
        String member = "channel-reader";
        db.update("INSERT INTO tb_user(username,password) VALUES (?,?)", member, java.util.UUID.randomUUID().toString());
        Long memberId = db.queryForObject("SELECT id FROM tb_user WHERE username=?", Long.class, member);
        var memberHeaders = new HttpHeaders();
        memberHeaders.setBearerAuth(JwtUtils.generateAccessToken(memberId, member));
        var read = client.exchange(path, HttpMethod.GET, new HttpEntity<Void>(memberHeaders), JsonNode.class);
        assertEquals(HttpStatus.OK, read.getStatusCode());
        assertEquals(body, read.getBody());
        var missing = client.exchange("/api/v1/deviceChannel/get/910029", HttpMethod.GET, request, JsonNode.class);
        assertEquals(HttpStatus.OK, missing.getStatusCode());
        assertEquals(500, missing.getBody().required("code").intValue());
        assertEquals(1, channels.listDeviceChannelDTO(null).size());
    }
}
