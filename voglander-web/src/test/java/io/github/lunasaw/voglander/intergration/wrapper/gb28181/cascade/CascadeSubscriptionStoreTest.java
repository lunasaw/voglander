package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.github.lunasaw.gbproxy.client.transmit.request.subscribe.SubscriptionDialogs.Checkpoint;
import io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant.SubType;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeSubscribeDTO;
import io.github.lunasaw.voglander.manager.manager.CascadeSubscribeManager;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class CascadeSubscriptionStoreTest {
    @Test
    void onlyRestoreActiveMatchingCheckpoint() {
        var manager = mock(CascadeSubscribeManager.class);
        var store = new CascadeSubscriptionStore(manager);
        var row = new CascadeSubscribeDTO();
        row.setStatus(1);
        row.setSn("42");
        row.setExpireTime(LocalDateTime.now().plusMinutes(1));
        row.setExtend("{\"other\":true}");
        when(manager.getByPlatformAndType("upper", SubType.MOBILE_POSITION)).thenReturn(row);
        when(manager.saveDialog(eq(row), eq("call"), anyString())).thenAnswer(args -> {
            row.setCallId(args.getArgument(1));
            row.setExtend(args.getArgument(2));
            return true;
        });
        var cp = new Checkpoint("client", "upper", "MobilePosition", "42", "call", "here", "there",
            "presence", null, "192.0.2.20:5060", "TCP", 7, 3);
        assertNull(store.active("upper", "MobilePosition"));
        store.save(cp);
        assertTrue(row.getExtend().contains("\"other\":true"));
        assertEquals(cp, store.active("upper", "MobilePosition"));
        assertNull(store.active("upper", "Catalog"));
        row.setSn("43");
        assertNull(store.active("upper", "MobilePosition"));
        row.setSn("42");
        row.setStatus(0);
        assertNull(store.active("upper", "MobilePosition"));
        row.setStatus(1);
        row.setExpireTime(LocalDateTime.now().minusSeconds(1));
        assertNull(store.active("upper", "MobilePosition"));
    }
}
