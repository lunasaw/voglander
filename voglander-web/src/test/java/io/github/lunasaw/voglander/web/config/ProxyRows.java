package io.github.lunasaw.voglander.web.config;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.github.lunasaw.voglander.manager.service.PushProxyService;
import io.github.lunasaw.voglander.manager.service.StreamProxyService;
import io.github.lunasaw.voglander.repository.entity.PushProxyDO;
import io.github.lunasaw.voglander.repository.entity.StreamProxyDO;
import io.github.lunasaw.voglander.repository.mapper.StreamProxyMapper;
import io.github.lunasaw.voglander.repository.mapper.StreamProxyMapper.Snapshot;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.springframework.beans.BeanWrapperImpl;
import org.springframework.jdbc.support.JdbcUtils;

/** Each Apifox scenario owns an isolated one-row store. All writes come from the production managers. */
final class ProxyRows {
    private Snapshot pull;
    private PushProxyDO push;
    private int inserts;
    private int deletes;

    ProxyRows(StreamProxyService pulls, PushProxyService pushes) {
        for (var entity : List.of(StreamProxyDO.class, PushProxyDO.class)) {
            if (TableInfoHelper.getTableInfo(entity) == null) {
                TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "mock"), entity);
            }
        }
        var mapper = mock(StreamProxyMapper.class);
        when(pulls.getBaseMapper()).thenReturn(mapper);
        when(pulls.save(any())).thenAnswer(i -> {
            assertNull(pull);
            var input = i.getArgument(0, StreamProxyDO.class);
            input.setId(41L);
            pull = new Snapshot();
            pull.setOnlineStatus(0);
            pull.setGeneration("initial");
            merge(input, pull);
            inserts++;
            return true;
        });
        when(pulls.getOne(any())).thenAnswer(i -> find(pull, i.getArgument(0)));
        when(pulls.page(any(), any())).thenAnswer(i -> page(i.getArgument(0), find(pull, i.getArgument(1))));
        when(pulls.writeLifecycle(any(), any())).thenCallRealMethod();
        when(mapper.updateById(any(StreamProxyDO.class))).thenAnswer(i -> {
            var input = i.getArgument(0, StreamProxyDO.class);
            assertEquals(pull.getId(), input.getId());
            merge(input, pull);
            return 1;
        });
        when(mapper.snapshots(any())).thenAnswer(i -> {
            var row = find(pull, i.getArgument(0));
            if (row == null) return List.of();
            var snapshot = new Snapshot();
            merge(row, snapshot);
            return List.of(snapshot);
        });
        when(mapper.lockTarget(anyLong())).thenAnswer(i -> {
            assertEquals(pull.getId(), i.getArgument(0, Long.class));
            return pull.getId();
        });
        when(mapper.registered(anyLong(), anyString(), any())).thenAnswer(i -> {
            assertEquals(pull.getId(), i.getArgument(0, Long.class));
            assertEquals(pull.getOperationId(), i.getArgument(2));
            pull.setGeneration(i.getArgument(1));
            return 1;
        });
        when(mapper.beginOperation(anyLong(), anyString(), any(), anyString())).thenAnswer(i -> {
            assertEquals(pull.getId(), i.getArgument(0, Long.class));
            assertEquals(pull.getGeneration(), i.getArgument(1));
            assertEquals(pull.getOperationId(), i.getArgument(2));
            pull.setOperationId(i.getArgument(3));
            return 1;
        });
        when(mapper.finishOperation(anyLong(), anyString(), any())).thenAnswer(i -> {
            assertEquals(pull.getId(), i.getArgument(0, Long.class));
            assertEquals(pull.getOperationId(), i.getArgument(1));
            pull.setOperationId(i.getArgument(2));
            return 1;
        });
        when(mapper.owned(any(), anyLong(), anyString(), anyString())).thenAnswer(i -> {
            assertEquals(pull.getId(), i.getArgument(1, Long.class));
            assertEquals(pull.getOperationId(), i.getArgument(2));
            assertEquals(pull.getGeneration(), i.getArgument(3));
            return i.getArgument(0);
        });
        when(pulls.count(any())).thenAnswer(i -> find(pull, i.getArgument(0)) == null ? 0L : 1L);
        when(pulls.remove(any())).thenAnswer(i -> {
            assertNotNull(find(pull, i.getArgument(0)));
            assertTrue(pull.getOperationId().startsWith("confirm:"));
            pull = null;
            deletes++;
            return true;
        });

        when(pushes.save(any())).thenAnswer(i -> {
            assertNull(push);
            var input = i.getArgument(0, PushProxyDO.class);
            input.setId(52L);
            push = new PushProxyDO();
            push.setOnlineStatus(0);
            merge(input, push);
            inserts++;
            return true;
        });
        when(pushes.getOne(any())).thenAnswer(i -> find(push, i.getArgument(0)));
        when(pushes.list(any(LambdaQueryWrapper.class))).thenAnswer(i -> find(push, i.getArgument(0)) == null ? List.of() : List.of(push));
        when(pushes.page(any(), any())).thenAnswer(i -> page(i.getArgument(0), find(push, i.getArgument(1))));
        when(pushes.updateById(any(PushProxyDO.class))).thenAnswer(i -> {
            var input = i.getArgument(0, PushProxyDO.class);
            assertEquals(push.getId(), input.getId());
            merge(input, push);
            return true;
        });
        when(pushes.removeById(any(PushProxyDO.class))).thenAnswer(i -> {
            assertEquals(push.getId(), i.getArgument(0, PushProxyDO.class).getId());
            push = null;
            deletes++;
            return true;
        });
    }

    private static final Pattern FILTER = Pattern.compile("([a-z_]+) = #\\{ew.paramNameValuePairs\\.(MPGENVAL\\d+)}");

    private static <T> T find(T row, LambdaQueryWrapper<?> query) {
        var segment = query.getSqlSegment();
        var values = query.getParamNameValuePairs();
        var conditions = FILTER.matcher(segment);
        int count = 0;
        boolean match = row != null;
        while (conditions.find()) {
            count++;
            if (match) {
                String field = JdbcUtils.convertUnderscoreNameToPropertyName(conditions.group(1));
                Object actual = new BeanWrapperImpl(row).getPropertyValue(field);
                match = Objects.equals(actual, values.get(conditions.group(2)));
            }
        }
        assertTrue(count > 0, segment);
        assertEquals(values.size(), count, segment);
        if (segment.contains("proxy_key IS NULL") && row instanceof Snapshot snapshot) {
            match &= snapshot.getProxyKey() == null;
        }
        return match ? row : null;
    }

    private static void merge(Object input, Object target) {
        var from = new BeanWrapperImpl(input);
        var to = new BeanWrapperImpl(target);
        for (var property : from.getPropertyDescriptors()) {
            String name = property.getName();
            if (to.isWritableProperty(name) && from.getPropertyValue(name) != null) {
                to.setPropertyValue(name, from.getPropertyValue(name));
            }
        }
    }

    private static <T> Page<T> page(Page<T> page, T row) {
        page.setRecords(row == null ? List.of() : List.of(row));
        page.setTotal(page.getRecords().size());
        return page;
    }

    void verifyRead(String handler, JSONObject response) {
        Object row = pull != null ? pull : push;
        if ("getPageWithConditions".equals(handler)) {
            var page = response.getJSONObject("data");
            assertEquals(row == null ? 0 : 1, page.getInteger("total"));
            var items = page.getJSONArray("items");
            assertEquals(page.getInteger("total"), items.size());
            if (row != null) compare(row, items.getJSONObject(0));
        } else if ("getById".equals(handler) || "getProxy".equals(handler)) {
            if (row == null) {
                assertFalse(response.containsKey("data"));
                assertEquals(500, response.get("code"));
            } else {
                compare(row, response.getJSONObject("data"));
            }
        }
    }

    private static void compare(Object row, JSONObject output) {
        var stored = new BeanWrapperImpl(row);
        assertEquals(stored.getPropertyValue("id"), output.getLong("id"));
        for (String field : List.of("app", "stream", "serverId", "status", "onlineStatus",
            "description", "proxyKey", row instanceof Snapshot ? "url" : "dstUrl")) {
            assertEquals(stored.getPropertyValue(field), output.get(field), field);
        }
    }

    void assertClosed(int expectedWrites) {
        assertNull(pull);
        assertNull(push);
        assertEquals(expectedWrites, inserts);
        assertEquals(expectedWrites, deletes);
    }
}
