package io.github.lunasaw.voglander.manager.manager;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.util.JwtUtils;
import io.github.lunasaw.voglander.manager.assembler.DeviceChannelAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.repository.entity.DeviceChannelDO;
import io.github.lunasaw.voglander.web.api.channel.req.DeviceChannelCreateReq;
import io.github.lunasaw.voglander.web.api.channel.req.DeviceChannelUpdateReq;

@DirtiesContext
@SuppressWarnings("deprecation")
class DeviceChannelConversionTest extends BaseAsyncTest {
    @TempDir static Path directory;
    @Autowired DeviceChannelAssembler assembler;
    @Autowired DeviceChannelManager channels;
    @Autowired JdbcTemplate db;
    @Autowired TestRestTemplate client;
    @Autowired ObjectMapper mapper;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("conversion.db") + "?busy_timeout=10000");
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("local.sip.server.enabled", () -> false);
        properties.add("local.sip.client.enabled", () -> false);
    }

    @Test
    void legacyAndTemplateWritesKeepDistinctExtensionRules() {
        assertNull(DeviceChannelDTO.convertDO(null));
        assertNull(DeviceChannelDTO.convertDTO(null));
        assertNull(assembler.doToDto(null));
        assertNull(assembler.dtoToDo(null));
        var dto = new DeviceChannelDTO();
        for (String raw : Arrays.asList(null, "", " ", "null", "malformed")) {
            dto.setExtend(raw);
            assertEquals("null", DeviceChannelDTO.convertDO(dto).getExtend());
            assertEquals(raw, assembler.dtoToDo(dto).getExtend());
        }
        var info = new DeviceChannelDTO.ExtendInfo();
        info.setChannelInfo("通道 A");
        dto.setExtendInfo(info);
        dto.setId(9L);
        dto.setDeviceId("device");
        dto.setChannelId("channel");
        dto.setName("name");
        dto.setStatus(0);
        dto.setStatusSource("MANUAL");
        dto.setMissingCount(3);
        var time = LocalDateTime.of(2025, 1, 2, 3, 4, 5, 123456789);
        dto.setCreateTime(time);
        dto.setUpdateTime(time.plusSeconds(1));
        dto.setLastSeenTime(time.plusSeconds(2));
        var row = DeviceChannelDTO.convertDO(dto);
        assertEquals(JSON.toJSONString(info), row.getExtend());
        assertEquals(row, assembler.dtoToDo(dto));
        dto.setExtend(row.getExtend());
        assertEquals(dto, DeviceChannelDTO.convertDTO(row));
        assertEquals(dto, assembler.doToDto(row));
        assertEquals(List.of(row), assembler.dtoListToDoList(List.of(dto)));
        assertEquals(List.of(dto), assembler.doListToDtoList(List.of(row)));
    }

    @Test
    void blankAndMalformedExtensionsKeepReadBehavior() {
        var row = new DeviceChannelDO();
        for (String raw : Arrays.asList(null, "", "  ", "null")) {
            row.setExtend(raw);
            var dto = DeviceChannelDTO.convertDTO(row);
            assertEquals(raw, dto.getExtend());
            assertEquals(new DeviceChannelDTO.ExtendInfo(), dto.getExtendInfo());
            assertEquals(dto, assembler.doToDto(row));
        }
        row.setExtend("malformed");
        var legacy = assertThrows(JSONException.class, () -> DeviceChannelDTO.convertDTO(row));
        var current = assertThrows(JSONException.class, () -> assembler.doToDto(row));
        assertEquals(legacy.getMessage(), current.getMessage());
    }

    private JsonNode exchange(HttpMethod method, String path, HttpEntity<?> request, int status) throws Exception {
        var response = client.exchange("/api/v1/deviceChannel/" + path, method, request, byte[].class);
        assertEquals(status, response.getStatusCode().value());
        byte[] bytes = response.getBody();
        assertNotNull(bytes);
        System.out.println("CHANNEL " + method + " " + path + " " + status + " " + bytes.length + " "
            + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        return mapper.readTree(bytes);
    }

    @Test
    void legacyHttpWritesAndBatchPreserveStoredExtensions() throws Exception {
        String file = db.queryForObject("SELECT file FROM pragma_database_list WHERE name='main'", String.class);
        assertTrue(Files.isSameFile(directory.resolve("conversion.db"), Path.of(file)));
        db.update("INSERT INTO tb_device(device_id,ip,port,server_ip) VALUES(?,?,?,?)", "dev", "127.0.0.1", 0, "127.0.0.1");
        var create = new DeviceChannelCreateReq();
        create.setDeviceId("dev");
        create.setChannelId("first");
        create.setName("通道");
        assertEquals(401, exchange(HttpMethod.POST, "createDeviceChannel", new HttpEntity<>(create), 401)
            .required("code").asInt());
        assertNull(channels.getDtoByDeviceId("dev", "first"));
        var headers = new HttpHeaders();
        headers.setBearerAuth(JwtUtils.generateAccessToken(1L, "admin"));
        var result = exchange(HttpMethod.POST, "createDeviceChannel", new HttpEntity<>(create, headers), 200);
        assertEquals(0, result.required("code").intValue());
        long id = result.required("data").longValue();
        assertEquals("null", channels.getDeviceChannelDTOById(id).getExtend());
        var update = new DeviceChannelUpdateReq();
        update.setId(id);
        update.setDeviceId("dev");
        update.setChannelId("first");
        update.setStatus(0);
        var info = new DeviceChannelUpdateReq.ExtendInfoReq();
        info.setChannelInfo("变更");
        update.setExtendInfo(info);
        assertEquals(401, exchange(HttpMethod.PUT, "updateDeviceChannel", new HttpEntity<>(update), 401)
            .required("code").asInt());
        assertEquals("null", channels.getDeviceChannelDTOById(id).getExtend());
        var updated = exchange(HttpMethod.PUT, "updateDeviceChannel", new HttpEntity<>(update, headers), 200);
        assertEquals(id, updated.required("data").longValue());
        assertEquals("变更", channels.getDtoByDeviceId("dev", "first").getExtendInfo().getChannelInfo());
        create.setChannelId("second");
        var batch = exchange(HttpMethod.POST, "insertBatch", new HttpEntity<>(List.of(create), headers), 200);
        assertEquals(0, batch.required("code").intValue());
        var second = channels.getDtoByDeviceId("dev", "second");
        assertEquals("null", second.getExtend());
        second.setExtendInfo(null);
        second.setExtend("ignored");
        assertEquals(1, channels.batchUpdateDeviceChannel(List.of(second)));
        assertEquals("null", channels.getDeviceChannelDTOById(second.getId()).getExtend());
        var page = channels.pageQuerySimple(1, 1);
        assertEquals(2, page.getTotal());
        assertEquals(2, page.getPages());
        page.getRecords().clear();
        var absent = new DeviceChannelDO();
        absent.setChannelId("absent");
        var empty = channels.listDeviceChannelDTO(absent);
        assertTrue(empty.isEmpty());
        empty.add(second);
        assertEquals(1, empty.size());
    }
}
