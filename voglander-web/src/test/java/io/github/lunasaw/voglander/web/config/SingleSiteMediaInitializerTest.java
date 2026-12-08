package io.github.lunasaw.voglander.web.config;

import java.util.Optional;

import io.github.lunasaw.voglander.manager.cluster.RegionalMediaStore;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaTopology;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SingleSiteMediaInitializerTest {
    private final MediaNodeManager nodes = mock(MediaNodeManager.class);
    private final RegionalMediaStore regional = mock(RegionalMediaStore.class);

    private SingleSiteMediaInitializer initializer(boolean stock) {
        var initializer = new SingleSiteMediaInitializer(nodes, regional);
        ReflectionTestUtils.setField(initializer, "serverId", "zlm-product");
        ReflectionTestUtils.setField(initializer, "port", 18082);
        ReflectionTestUtils.setField(initializer, "secret", "unit-only-secret");
        ReflectionTestUtils.setField(initializer, "stockCluster", stock);
        return initializer;
    }

    @Test
    void seedsTwoOfflineIdentitiesAndTheirRegionsWithoutEnablingDispatch() {
        when(regional.read()).thenReturn(Optional.of(RegionalMediaTopology.empty()));
        initializer(true).run(null);
        var media = ArgumentCaptor.forClass(MediaNodeDTO.class);
        verify(nodes, times(2)).createMediaNode(media.capture());
        var primary = media.getAllValues().get(0);
        assertEquals("zlm-product", primary.getServerId());
        assertEquals("http://127.0.0.1:18082", primary.getHost());
        assertEquals("北京", primary.getName());
        var secondary = media.getAllValues().get(1);
        assertEquals("zlm-shanghai", secondary.getServerId());
        assertEquals("http://media-shanghai:18082", secondary.getHost());
        assertEquals("上海", secondary.getName());
        for (var node : media.getAllValues()) {
            assertEquals(0, node.getStatus());
            assertNull(node.getKeepalive());
        }
        var topology = ArgumentCaptor.forClass(RegionalMediaTopology.class);
        verify(regional).replace(topology.capture(), eq("system-stock-media"));
        assertEquals("beijing", topology.getValue().nodes().get("zlm-product").region());
        assertEquals("shanghai", topology.getValue().nodes().get("zlm-shanghai").region());
        assertFalse(topology.getValue().dispatchEnabled());
        assertTrue(topology.getValue().deviceRegions().isEmpty());
    }

    @Test
    void leavesExistingNodesAndRegionalPolicyUntouchedOnRestart() {
        when(nodes.getDTOByServerId(anyString())).thenReturn(new MediaNodeDTO());
        when(regional.read()).thenReturn(Optional.of(RegionalMediaTopology.empty().next()));
        initializer(true).run(null);
        verify(nodes, never()).createMediaNode(any());
        verify(regional, never()).replace(any(), anyString());
    }

    @Test
    void isolatedLabRetainsOnlyTheTraditionalLocalNode() {
        initializer(false).run(null);
        verify(nodes, never()).getDTOByServerId("zlm-shanghai");
        verify(nodes).createMediaNode(any());
        verifyNoInteractions(regional);
    }
}
