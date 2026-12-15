package io.github.lunasaw.voglander.service.image;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;
import org.junit.jupiter.api.Test;

import io.github.lunasaw.voglander.common.constant.device.DeviceConstant;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.ImageCollectionRegionBindingManager;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;

class ImageCollectionRegionServiceTest {
    private final DeviceManager devices = mock(DeviceManager.class);
    private final DeviceChannelManager channels = mock(DeviceChannelManager.class);

    @Test
    void directoryAndCandidatesAreVersionedAndDefaultToNoDeviceBinding() {
        var service = service("", "");
        assertEquals("fixture-v1", service.directory(null, null).regionVersion());
        assertEquals("440000", service.directory(null, null).items().get(0).code());
        assertTrue(service.candidates("440100", "fixture-v1").items().isEmpty());
        assertThrows(ServiceException.class, () -> service.candidates("440100", "old"));
        assertThrows(ServiceException.class, () -> service.snapshot("A", "A", "440100", "fixture-v1"));
        verifyNoInteractions(devices, channels);
    }

    @Test
    void provinceFindsOnlineDescendantsOnlyAndSnapshotUsesBoundCity() {
        var service = service("fixture-v1", "d1/c1=440100,d2/c2=440600");
        DeviceDTO primary = new DeviceDTO();
        primary.setType(1);
        primary.setDeviceId("d1");
        primary.setName("演示");
        primary.setStatus(DeviceConstant.Status.ONLINE);
        DeviceChannelDTO channel = new DeviceChannelDTO();
        channel.setDeviceId("d1");
        channel.setChannelId("c1");
        channel.setStatus(DeviceConstant.Status.ONLINE);
        when(devices.getDtoByDeviceId("d1")).thenReturn(primary);
        when(channels.getDtoByDeviceId("d1", "c1")).thenReturn(channel);
        var results = service.candidates("440000", "fixture-v1").items();
        assertEquals(1, results.size());
        assertEquals("GB28181", results.get(0).protocol());
        assertEquals("440100", results.get(0).regionCode());
        var snapshot = service.snapshot("d1", "c1", "440000", "fixture-v1");
        assertEquals(List.of("440100", "440000"), snapshot.lineage());
        assertThrows(ServiceException.class, () -> service.snapshot("d1", "c1", "440600", "fixture-v1"));
    }

    @Test
    void partialFiltersAndDuplicateOrStaleBindingsFailClosed() {
        assertFalse(ImageCollectionRegionService.hasSelection(null, null));
        assertThrows(ServiceException.class, () -> ImageCollectionRegionService.hasSelection("440000", null));
        assertThrows(IllegalArgumentException.class, () -> service("fixture-v1", "d1/c1=440100,d1/c1=440600"));
        assertTrue(service("other", "d1/c1=440100").candidates("440000", "fixture-v1").items().isEmpty());
    }

    @Test
    void runtimeEmptySettingsAndStaleDatabaseVersionDoNotRestoreLegacyAssignments() {
        var store = mock(ImageCollectionRegionBindingManager.class);
        when(store.current()).thenReturn(new ImageCollectionRegionBindingManager.Revision(0, null, null),
            new ImageCollectionRegionBindingManager.Revision(1, "fixture-v1", "[]"),
            new ImageCollectionRegionBindingManager.Revision(2, "past-version", "[{\"deviceId\":\"d\",\"channelId\":\"c\",\"regionCode\":\"440100\"}]"));
        var service = new ImageCollectionRegionService(new TianyanRegionCatalog(false, "", "", ""),
            devices, channels, store, "fixture-v1", "d/c=440100");
        assertEquals("LEGACY", service.settings().source());
        var persisted = service.settings();
        assertEquals("DATABASE", persisted.source());
        assertTrue(persisted.bindings().isEmpty());
        assertTrue(service.settings().bindings().isEmpty());
        verifyNoInteractions(devices, channels);
    }

    private ImageCollectionRegionService service(String version, String config) {
        var store = mock(ImageCollectionRegionBindingManager.class);
        when(store.current()).thenReturn(new ImageCollectionRegionBindingManager.Revision(0, null, null));
        return new ImageCollectionRegionService(new TianyanRegionCatalog(false, "", "", ""), devices, channels, store, version, config);
    }
}
