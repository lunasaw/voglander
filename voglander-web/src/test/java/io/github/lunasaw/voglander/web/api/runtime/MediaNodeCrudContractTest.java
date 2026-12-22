package io.github.lunasaw.voglander.web.api.runtime;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MediaNodeCrudContractTest extends MediaNodeCrud {
    MediaNodeCrudContractTest() throws Exception {
        super();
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
