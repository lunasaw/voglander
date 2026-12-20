package io.github.lunasaw.voglander.web.api.runtime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.StreamSupport;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.manager.assembler.MediaNodeAssembler;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.service.MediaNodeService;
import io.github.lunasaw.voglander.repository.entity.MediaNodeDO;
import io.github.lunasaw.voglander.web.api.medianode.MediaNodeController;
import io.github.lunasaw.voglander.web.api.medianode.assembler.MediaNodeWebAssembler;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/** Private #287 v4 steps. Real MVC and manager, one synthetic node per isolated store. */
class MediaNodeCrudContractIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final MediaNodeService store = mock(MediaNodeService.class);
    private final Map<Long, MediaNodeDO> rows = new LinkedHashMap<>();
    private final MockMvc mvc;
    private final JsonNode scenarios;
    private long key = 70;

    MediaNodeCrudContractIT() throws Exception {
        var bytes = Files.readAllBytes(Path.of(System.getenv("VOG_APIFOX_CONTRACT")));
        assertEquals("6dd606ff555837ffb26a1ff3d434a660cdc782e9073bd8035bc9e6038968d71f",
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        scenarios = JSON.readTree(bytes).required("scenarioIndex");
        var nodes = new MediaNodeManager();
        setField(nodes, "mediaNodeService", store);
        setField(nodes, "cacheManager", mock(CacheManager.class));
        setField(nodes, "mediaNodeAssembler", new MediaNodeAssembler());
        var controller = new MediaNodeController();
        setField(controller, "mediaNodeManager", nodes);
        setField(controller, "mediaNodeWebAssembler", new MediaNodeWebAssembler());
        var proxy = new AspectJProxyFactory(controller);
        proxy.setProxyTargetClass(true);
        proxy.addAspect(new ControllerExceptionLogAspect());
        mvc = MockMvcBuilders.standaloneSetup((Object) proxy.getProxy())
            .setControllerAdvice(new GlobalExceptionHandler()).addInterceptors(new JwtAuthInterceptor(StateContract.auth())).build();
        when(store.findByServerId(anyString())).thenAnswer(c -> rows.values().stream()
            .filter(r -> r.getServerId().equals(c.getArgument(0))).findFirst().orElse(null));
        when(store.getById(anyLong())).thenAnswer(c -> rows.get(c.getArgument(0)));
        when(store.save(any())).thenAnswer(c -> {
            MediaNodeDO row = c.getArgument(0);
            row.setId(++key);
            return rows.put(key, row) == null;
        });
        when(store.removeById(anyLong())).thenAnswer(c -> rows.remove(c.getArgument(0)) != null);
        when(store.updateById(any(MediaNodeDO.class))).thenAnswer(c -> {
            MediaNodeDO patch = c.getArgument(0);
            var row = rows.get(patch.getId());
            if (row == null) return false;
            if (patch.getName() != null) row.setName(patch.getName());
            if (patch.getStatus() != null) row.setStatus(patch.getStatus());
            return true;
        });
        when(store.getOne(any())).thenAnswer(c -> rows.values().stream().findFirst().orElse(null));
        when(store.list(any(Wrapper.class))).thenAnswer(c -> List.copyOf(rows.values()));
        when(store.page(any(Page.class), any())).thenAnswer(c -> {
            Page<MediaNodeDO> page = c.getArgument(0);
            page.setTotal(rows.size());
            return page.setRecords(List.copyOf(rows.values()));
        });
    }

    private JsonNode call(int scenario, int number, String id) throws Exception {
        var steps = StreamSupport.stream(scenarios.spliterator(), false).filter(s -> s.path("id").asInt() == scenario)
            .findFirst().orElseThrow().required("steps");
        var step = steps.required(number - 1);
        assertFalse(step.required("disable").asBoolean());
        assertEquals(number, step.get("number").asInt());
        var q = step.required("customHttpRequest");
        String uri = expand(q.required("path").asText(), id);
        var req = request(HttpMethod.valueOf(q.get("method").asText().toUpperCase(Locale.ROOT)), uri)
            .header("Authorization", "Bearer qaToken");
        if (q.at("/requestBody/data").isTextual()) req.contentType("application/json")
            .content(expand(q.at("/requestBody/data").asText(), id));
        var response = mvc.perform(req).andReturn().getResponse();
        var body = JSON.readTree(response.getContentAsByteArray());
        var script = q.at("/postProcessors/0/data").asText();
        assertTrue(script.contains("status(" + response.getStatus() + ")"));
        assertTrue(body.required("code").isIntegralNumber());
        assertTrue(script.contains("业务码 " + body.get("code").asText() + "\""), () -> "Step " + number);
        return body;
    }

    private static String expand(String input, String id) {
        String value = input.replace("{{qaStamp}}", "287").replace("{{qaAssetId}}", id);
        assertFalse(value.contains("{{"));
        return value;
    }

    @Test
    void createEditPageAndDelete() throws Exception {
        int s = 9147913;
        var key = call(s, 2, "").required("data");
        assertTrue(key.isIntegralNumber() && key.asLong() > 0);
        var id = key.asText();
        for (int i = 3; i <= 4; i++) assertEquals(key, call(s, i, id).at("/data/id"));
        assertEquals(1, call(s, 5, id).at("/data").size());
        when(store.list(any(Wrapper.class))).thenReturn(List.of());
        for (int i = 6; i <= 7; i++) assertTrue(call(s, i, id).at("/data").isEmpty());
        for (int i = 8; i <= 9; i++) {
            var page = call(s, i, id).required("data");
            assertEquals(1, page.required("total").asInt());
            assertEquals(key, page.at("/items/0/id"));
        }
        assertEquals(key, call(s, 10, id).required("data"));
        assertEquals("QA Edited", call(s, 11, id).at("/data/name").asText());
        assertEquals("状态更新成功", call(s, 12, id).get("msg").asText());
        var offline = call(s, 13, id).required("data");
        assertEquals(0, offline.required("status").intValue());
        assertEquals("qa-reg-287", offline.required("serverId").asText());
        assertEquals(key, offline.required("id"));
        assertEquals("删除成功", call(s, 14, id).get("msg").asText());
        assertEquals("节点不存在", call(s, 15, id).get("msg").asText());
        assertTrue(rows.isEmpty());
    }

    @Test
    void batchWritesAndThreeDeletionSelectorsReadBack() throws Exception {
        int s = 9147914;
        call(s, 2, "");
        var id = call(s, 3, "").at("/data/id").asText();
        assertFalse(id.isBlank());
        call(s, 4, id);
        assertEquals("QA Edited", call(s, 5, id).at("/data/name").asText());
        for (int i : List.of(6, 9, 12)) {
            if (i > 6) id = call(s, i - 1, "").required("data").asText();
            assertEquals(1, rows.size());
            call(s, i, id);
            assertEquals("节点不存在", call(s, i + 1, id).get("msg").asText());
            assertTrue(rows.isEmpty());
        }
    }
}
