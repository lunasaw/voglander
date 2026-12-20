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
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/** Generated #287 v4 steps. Real MVC and manager, one synthetic node per isolated store. */
class MediaNodeCrud {
    private static final ObjectMapper JSON = new ObjectMapper();
    final MediaNodeService store = mock(MediaNodeService.class);
    final Map<Long, MediaNodeDO> rows = new LinkedHashMap<>();
    private final MockMvc mvc;
    private final JsonNode scenarios;
    private long key = 70;

    MediaNodeCrud() throws Exception {
        var file = Path.of("scripts/backend-regression/node-287.json");
        var bytes = Files.readAllBytes(Files.exists(file) ? file : Path.of("..").resolve(file));
        assertEquals("ee9b9243e08375e028e41586527b67c89a4055414261aa180326b1e429882548",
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

    JsonNode call(int scenario, int number, String id) throws Exception {
        var steps = StreamSupport.stream(scenarios.spliterator(), false).filter(s -> s.path("id").asInt() == scenario)
            .findFirst().orElseThrow().required("steps");
        var step = steps.required(number - 2);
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
        assertEquals(step.required("http").intValue(), response.getStatus());
        assertTrue(body.required("code").isIntegralNumber());
        assertEquals(step.required("code"), body.get("code"), "Step " + number);
        return body;
    }

    private static String expand(String input, String id) {
        String value = input.replace("{{qaStamp}}", "287").replace("{{qaAssetId}}", id);
        assertFalse(value.contains("{{"));
        return value;
    }

}
