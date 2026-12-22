package io.github.lunasaw.voglander.web.api.menu;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.util.List;

import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.github.lunasaw.voglander.manager.manager.MenuManager;
import io.github.lunasaw.voglander.manager.service.MenuService;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.entity.MenuDO;
import io.github.lunasaw.voglander.web.api.runtime.SharedApifox;
import io.github.lunasaw.voglander.web.assembler.MenuWebAssembler;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;

class MenuWriteContractTest {
    private static final String PATH = "/system/menu";
    private final ObjectMapper mapper = new ObjectMapper();
    private final MenuService storage = mock(MenuService.class);
    private final MenuManager manager = new MenuManager();
    private MenuDO saved;
    private MockMvc mvc;
    private ObjectNode draft;

    @BeforeEach
    void setup() throws Exception {
        if (TableInfoHelper.getTableInfo(MenuDO.class) == null) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "mock"), MenuDO.class);
        }
        var locks = mock(RedisLockUtil.class);
        when(locks.acquireForWrite(anyString(), eq(5))).thenReturn(mock(RedisLockUtil.WriteLock.class));
        ReflectionTestUtils.setField(manager, "menuService", storage);
        ReflectionTestUtils.setField(manager, "redisLockUtil", locks);
        var controller = new MenuController();
        ReflectionTestUtils.setField(controller, "menuManager", manager);
        ReflectionTestUtils.setField(controller, "menuWebAssembler", new MenuWebAssembler());
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();

        var readback = SharedApifox.response("menu:disabled", "GET", PATH + "/list");
        draft = (ObjectNode) mapper.readTree(readback.body()).requiredAt("/data/0");
        long id = draft.remove("id").longValue();
        draft.remove(List.of("children", "redirect"));
        draft.put("pid", draft.path("pid").asText());
        when(storage.save(any(MenuDO.class))).thenAnswer(invocation -> {
            saved = invocation.getArgument(0);
            saved.setId(id);
            return true;
        });
        when(storage.getById(id)).thenAnswer(invocation -> saved);
        when(storage.updateById(any(MenuDO.class))).thenAnswer(invocation -> {
            saved = invocation.getArgument(0);
            return true;
        });
        when(storage.list(any(LambdaQueryWrapper.class))).thenAnswer(invocation -> {
            LambdaQueryWrapper<MenuDO> query = invocation.getArgument(0);
            assertFalse(query.getSqlSegment().contains("status ="), "Management must retain disabled rows");
            return List.of(saved);
        });
    }

    @Test
    void writesDisabledMenuAndSeparatesRouteFromTitle() throws Exception {
        var created = SharedApifox.response("page:SystemMenu:save", "POST", PATH);
        check(post(PATH).content(mapper.writeValueAsBytes(draft)), created);
        assertEquals(0, saved.getStatus());
        assertEquals(draft.path("name").textValue(), saved.getMenuCode());
        assertEquals(draft.at("/meta/title").textValue(), saved.getMenuName());
        check(get(PATH + "/list"), SharedApifox.response("menu:disabled", "GET", PATH + "/list"));
        draft.put("status", 1);
        update();
        assertEquals(1, saved.getStatus());
        draft.put("status", 0);
        update();
        check(get(PATH + "/list"), SharedApifox.response("menu:disabled", "GET", PATH + "/list"));
    }

    @Test
    void omissionStillEnablesOnBothWrites() throws Exception {
        draft.remove("status");
        check(post(PATH).content(mapper.writeValueAsBytes(draft)), SharedApifox.response("page:SystemMenu:save", "POST", PATH));
        assertEquals(1, saved.getStatus());
        saved.setStatus(0);
        update();
        assertEquals(1, saved.getStatus());
    }

    @Test
    void invalidStatusAndDuplicateMenuNeverReachStorage() throws Exception {
        for (int status : List.of(-1, 2)) {
            draft.put("status", status);
            check(post(PATH).content(mapper.writeValueAsBytes(draft)), SharedApifox.response("menu:invalidStatus", "POST", PATH));
        }
        verifyNoInteractions(storage);
        draft.put("status", 0);
        when(storage.count(any(LambdaQueryWrapper.class))).thenReturn(1L);
        check(post(PATH).content(mapper.writeValueAsBytes(draft)), SharedApifox.response("menu:duplicate", "POST", PATH));
        verify(storage, never()).save(any(MenuDO.class));
    }

    @Test
    void nameCheckUsesRouteCodeAndExcludesCurrentId() throws Exception {
        when(storage.count(any(LambdaQueryWrapper.class))).thenAnswer(invocation -> {
            LambdaQueryWrapper<MenuDO> filter = invocation.getArgument(0);
            var where = filter.getSqlSegment();
            assertTrue(where.contains("menu_code"));
            assertFalse(where.contains("menu_name"));
            assertTrue(where.contains("id <>"));
            assertTrue(filter.getParamNameValuePairs().containsValue(draft.path("name").asText()));
            return 0L;
        });
        check(get(PATH + "/name-exists").param("name", draft.path("name").asText()).param("id", "30"),
            SharedApifox.response(17900969, "GET", PATH + "/name-exists"));
        verify(storage).count(any(LambdaQueryWrapper.class));
    }

    private void update() throws Exception {
        check(put(PATH + "/{id}", saved.getId()).content(mapper.writeValueAsBytes(draft)),
            SharedApifox.response("menu:updated", "PUT", PATH + "/{id}"));
    }

    private void check(MockHttpServletRequestBuilder request, SharedApifox.Response expected) throws Exception {
        var response = mvc.perform(request.contentType(MediaType.APPLICATION_JSON)).andReturn().getResponse();
        assertEquals(expected.status(), response.getStatus());
        assertEquals(mapper.readTree(expected.body()), mapper.readTree(response.getContentAsByteArray()));
    }
}
