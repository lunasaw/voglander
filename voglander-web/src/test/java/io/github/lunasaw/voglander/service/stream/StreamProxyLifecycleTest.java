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
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.StreamProxyZlmWrapperService;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.zlm.entity.StreamKey;
import com.luna.common.dto.ResultDTOUtils;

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
    @Mock private StreamProxyZlmWrapperService remote;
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
        var target = new StreamProxyManager.Target(stored, "generation", null);
        var intent = new StreamProxyManager.Operation(target, "operation");
        when(proxies.targetById(42L)).thenReturn(target);
        when(proxies.begin(target, true)).thenReturn(intent);
        when(proxies.stillMatchesDeletion(intent, null, false)).thenReturn(true);
        var node = new MediaNodeDTO();
        node.setEnabled(true);
        node.setHost("http://node.invalid");
        var flag = new StreamKey.StringDelFlag();
        flag.setFlag("true");
        when(nodes.getDTOByServerId("stored")).thenReturn(node);
        when(remote.deleteStreamProxy(any())).thenReturn(ResultDTOUtils.success(flag));
        when(remote.confirmsProxyAbsent(any())).thenReturn(true);
        when(proxies.stillMatchesDeletion(intent, null, true)).thenReturn(true);
        when(proxies.removeConfirmed(intent, null)).thenReturn(true);
        assertTrue(service.deleteStreamProxyWithTermination(request));
        var order = inOrder(proxies, nodes, remote);
        order.verify(proxies).targetById(42L);
        order.verify(proxies).begin(target, true);
        order.verify(proxies).stillMatchesDeletion(intent, null, false);
        order.verify(nodes).getDTOByServerId("stored");
        order.verify(remote).deleteStreamProxy(any());
        order.verify(remote).confirmsProxyAbsent(any());
        order.verify(proxies).stillMatchesDeletion(intent, null, true);
        order.verify(remote).confirmsProxyAbsent(any());
        order.verify(proxies).removeConfirmed(intent, null);
        verifyNoMoreInteractions(proxies, nodes, remote);
    }

    @Test
    void missingIdDoesNotFallBackToAnotherStream() {
        StreamProxyDTO request = new StreamProxyDTO();
        request.setId(42L);
        request.setApp("live");
        request.setStream("other");
        assertTrue(service.deleteStreamProxyWithTermination(request));
        verify(proxies).targetById(42L);
        verifyNoMoreInteractions(proxies, nodes, remote);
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
