package io.github.lunasaw.voglander.service.stream;

import io.github.lunasaw.voglander.manager.assembler.StreamProxyAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.StreamProxyDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.StreamProxyManager;
import io.github.lunasaw.voglander.repository.entity.StreamProxyDO;
import io.github.lunasaw.voglander.service.stream.impl.StreamProxyBizServiceImpl;
import io.github.lunasaw.voglander.web.api.zlm.assembler.StreamProxyWebAssembler;
import io.github.lunasaw.voglander.web.api.zlm.req.StreamProxyCreateReq;
import io.github.lunasaw.voglander.web.api.zlm.req.StreamProxyUpdateReq;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class StreamProxyLifecycleTest {
    @Mock private StreamProxyManager proxies;
    @Mock private MediaNodeManager nodes;
    @InjectMocks private StreamProxyBizServiceImpl service;

    private final StreamProxyWebAssembler web = new StreamProxyWebAssembler();
    private final StreamProxyAssembler persistence = new StreamProxyAssembler();

    @Test
    void omittedExtensionRemainsAbsentAndLegacyNullIsReadable() {
        assertNull(web.createReqToDto(new StreamProxyCreateReq()).getExtend());
        assertNull(web.updateReqToDto(new StreamProxyUpdateReq()).getExtend());
        StreamProxyDO row = new StreamProxyDO();
        for (String extend : new String[] {null, "null", "  null  ", ""}) {
            row.setExtend(extend);
            StreamProxyDTO dto = persistence.doToDto(row);
            assertNull(dto.getExtend());
            assertNull(web.dtoToVo(dto).getSchema());
        }
        row.setExtend("{\"schema\":\"rtsp\"}");
        assertEquals("rtsp", web.dtoToVo(persistence.doToDto(row)).getSchema());
    }

    @Test
    void batchDeletionPreservesExactRawExtensionAlongsideApp() {
        String filter = "{ \"schema\": \"rtsp\" }";
        var dto = web.batchDeleteToDto(Map.of("app", "live", "extend", filter));
        var entity = persistence.dtoToDo(dto);
        assertEquals("live", entity.getApp());
        assertEquals(filter, entity.getExtend());
        var nested = web.batchDeleteToDto(Map.of("app", "live", "streamProxyExtendReq", Map.of("schema", "rtsp")));
        assertEquals("rtsp", nested.getExtendObj().getSchema());
        assertNotNull(persistence.dtoToDo(nested).getExtend());
    }

    @Test
    void unsupportedOrConflictingFiltersCannotBroadenBatchDeletion() {
        assertThrows(IllegalArgumentException.class, () -> web.batchDeleteToDto(Map.of("app", "live", "unknown", 1)));
        assertThrows(IllegalArgumentException.class, () -> web.batchDeleteToDto(Map.of("app", "live",
            "streamProxyExtendReq", Map.of("unsupported", true))));
        assertThrows(IllegalArgumentException.class, () -> web.batchDeleteToDto(Map.of("app", "live",
            "extend", "{}", "streamProxyExtendReq", Map.of("schema", "rtsp"))));
        assertThrows(IllegalArgumentException.class, () -> web.batchDeleteToDto(Map.of("app", "live", "extend", " ")));
    }

    @Test
    void deleteUsesPersistedIdentityAndTerminatesOnce() {
        StreamProxyDTO request = new StreamProxyDTO();
        request.setId(42L);
        request.setServerId("stale");
        request.setExtend("null");
        StreamProxyDTO stored = new StreamProxyDTO();
        stored.setId(42L);
        stored.setServerId("stored");
        stored.setProxyKey("online");
        when(proxies.getById(42L)).thenReturn(stored);
        when(proxies.deleteStreamProxy(same(stored), anyString())).thenReturn(true);
        assertTrue(service.deleteStreamProxyWithTermination(request));
        var order = inOrder(proxies, nodes);
        order.verify(proxies).getById(42L);
        order.verify(nodes).getDTOByServerId("stored");
        order.verify(proxies).deleteStreamProxy(same(stored), anyString());
        verifyNoMoreInteractions(proxies, nodes);
    }

    @Test
    void missingIdDoesNotFallBackToAnotherStream() {
        StreamProxyDTO request = new StreamProxyDTO();
        request.setId(42L);
        request.setApp("live");
        request.setStream("other");
        assertTrue(service.deleteStreamProxyWithTermination(request));
        verify(proxies).getById(42L);
        verifyNoMoreInteractions(proxies, nodes);
    }

    @Test
    void directManagerDeleteAlsoRejectsEmptyConditions() {
        StreamProxyManager manager = new StreamProxyManager();
        assertThrows(IllegalArgumentException.class, () -> manager.deleteOne(new StreamProxyDTO()));
        assertThrows(IllegalArgumentException.class, () -> manager.deleteBatch(new StreamProxyDTO()));
    }

    @Test
    void emptySelectorCannotDeleteAnArbitraryRecord() {
        assertThrows(IllegalArgumentException.class,
            () -> service.deleteStreamProxyWithTermination(new StreamProxyDTO()));
        verifyNoInteractions(proxies, nodes);
    }
}
