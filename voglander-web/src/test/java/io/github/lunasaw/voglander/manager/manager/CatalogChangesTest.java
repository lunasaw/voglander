package io.github.lunasaw.voglander.manager.manager;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.lunasaw.voglander.manager.assembler.DeviceChannelAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.repository.entity.DeviceChannelDO;

import static org.junit.jupiter.api.Assertions.*;

class CatalogChangesTest {
    private final LocalDateTime now = LocalDateTime.of(2024, 10, 1, 8, 15);
    private final DeviceChannelAssembler assembler = new DeviceChannelAssembler();

    @Test
    void skipsNullsAndKeepsFirstPositionWithLastValue() {
        var first = entry("one", "old");
        var last = entry("one", "new");
        var batch = CatalogChanges.index(Arrays.asList(null, first, entry(null, "invalid"),
            entry("two", "second"), last, entry("", "blank")));
        assertEquals(List.of("one", "two", ""), List.copyOf(batch.keySet()));
        assertSame(last, batch.get("one"));
        assertTrue(CatalogChanges.index(Arrays.asList(null, entry(null, "invalid"))).isEmpty());
    }

    @Test
    void assignsSnapshotIdsAndInitializesOnlyNewRows() {
        var current = entry("known", "updated");
        var added = entry("new", "new");
        var batch = CatalogChanges.index(List.of(current, added));
        var previous = stored(11L);
        var changes = CatalogChanges.plan(batch, Map.of("known", previous), assembler, now);
        assertEquals(1, changes.inserts().size());
        assertEquals(1, changes.updates().size());
        var inserted = changes.inserts().get(0);
        var updated = changes.updates().get(0);
        assertEquals(11L, updated.getId());
        assertEquals("updated", updated.getName());
        assertEquals(4, updated.getMissingCount());
        assertEquals(now.minusDays(1), updated.getCreateTime());
        assertEquals(now, updated.getUpdateTime());
        assertEquals("new", inserted.getChannelId());
        assertEquals(0, inserted.getMissingCount());
        assertEquals(now, inserted.getCreateTime());
        assertEquals(now, inserted.getUpdateTime());
        assertEquals(now.minusMinutes(10), inserted.getLastSeenTime());
        assertNull(current.getId());
        assertNull(previous.getUpdateTime());
        assertEquals(4, added.getMissingCount());
    }

    @Test
    void missingIdsFollowSnapshotOrderAcrossBatchBoundary() {
        var snapshot = new LinkedHashMap<String, DeviceChannelDO>();
        for (long i = 0; i < 502; i++) {
            snapshot.put("c" + i, stored(i + 1));
        }
        var input = CatalogChanges.index(List.of(entry("c1", "present"), entry("new", "added")));
        var missing = CatalogChanges.missingIds(input.keySet(), snapshot);
        assertEquals(501, missing.size());
        assertEquals(1L, missing.get(0));
        assertEquals(3L, missing.get(1));
        assertEquals(502L, missing.get(500));
        assertTrue(CatalogChanges.missingIds(snapshot.keySet(), snapshot).isEmpty());
    }

    private DeviceChannelDTO entry(String key, String name) {
        var value = new DeviceChannelDTO();
        value.setChannelId(key);
        value.setName(name);
        value.setMissingCount(4);
        value.setCreateTime(now.minusDays(1));
        value.setLastSeenTime(now.minusMinutes(10));
        return value;
    }

    private static DeviceChannelDO stored(long id) {
        var value = new DeviceChannelDO();
        value.setId(id);
        return value;
    }
}
