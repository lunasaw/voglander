package io.github.lunasaw.voglander.service.stream.impl;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.luna.common.dto.ResultDTO;
import com.luna.common.dto.ResultDTOUtils;
import com.luna.common.dto.constant.ResultCode;

import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.PushProxyZlmWrapperService;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.PushProxyDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.PushProxyManager;
import io.github.lunasaw.zlm.entity.StreamKey;

@ExtendWith(MockitoExtension.class)
class PushProxyLifecycleResultTest {

    private static final Long ID = 42L;
    private static final String SERVER_ID = "node-42";
    private static final String KEY = "existing-proxy";
    private static final String NEW_KEY = "new-proxy";

    @Mock private PushProxyManager proxies;
    @Mock private MediaNodeManager nodes;
    @Mock private PushProxyZlmWrapperService remote;

    @InjectMocks private PushProxyBizServiceImpl service;

    @Test
    void stopMarksOfflineWhenRemoteDeletesProxy() {
        assertConfirmedStop("true");
    }

    @Test
    void stopMarksOfflineWhenRemoteConfirmsKeyAlreadyAbsent() {
        assertConfirmedStop("false");
    }

    @Test
    void stopPreservesStateWhenNodeIsMissing() {
        existingProxy(KEY);

        assertFalse(service.stopPushProxy(ID));

        verify(proxies).get(argThat(dto -> ID.equals(dto.getId())));
        verify(nodes).getDTOByServerId(SERVER_ID);
        verifyNoInteractions(remote);
        verifyNoMoreInteractions(proxies);
    }

    @Test
    void stopPreservesStateWhenNodeIsDisabled() {
        existingProxy(KEY);
        node(false);

        assertFalse(service.stopPushProxy(ID));

        verify(proxies).get(argThat(dto -> ID.equals(dto.getId())));
        verifyNoInteractions(remote);
        verifyNoMoreInteractions(proxies);
    }

    @Test
    void stopPreservesStateWhenRemoteReturnsNull() {
        assertUnconfirmedStop(null);
    }

    @Test
    void stopPreservesStateWhenRemoteDataIsMissing() {
        assertUnconfirmedStop(ResultDTOUtils.success(null));
    }

    @Test
    void stopPreservesStateWhenRemoteFlagIsMissing() {
        assertUnconfirmedStop(ResultDTOUtils.success(deleteFlag(null)));
    }

    @Test
    void stopPreservesStateWhenRemoteFlagIsUnrecognized() {
        assertUnconfirmedStop(ResultDTOUtils.success(deleteFlag("unknown")));
    }

    @Test
    void stopPreservesStateWhenRemoteResultIsUnsuccessful() {
        assertUnconfirmedStop(ResultDTOUtils.failure(ResultCode.ERROR_SYSTEM_EXCEPTION, "failed", deleteFlag("true")));
    }

    @Test
    void stopPreservesStateWhenRemoteThrows() {
        existingProxy(KEY);
        node(true);
        when(remote.deletePushProxy(any())).thenThrow(new IllegalStateException("timeout"));

        assertFalse(service.stopPushProxy(ID));

        verifyUnconfirmedStop();
    }

    @Test
    void stopWithNoLocalRecordRemainsIdempotent() {
        assertTrue(service.stopPushProxy(ID));

        verify(proxies).get(argThat(dto -> ID.equals(dto.getId())));
        verifyNoMoreInteractions(proxies);
        verifyNoInteractions(nodes, remote);
    }

    @Test
    void stopWithBlankKeyRemainsIdempotent() {
        existingProxy(" ");
        when(proxies.updatePushProxyOnlineStatus(eq(ID), eq(0), anyString())).thenReturn(true);

        assertTrue(service.stopPushProxy(ID));

        verify(proxies).get(argThat(dto -> ID.equals(dto.getId())));
        verify(proxies).updatePushProxyOnlineStatus(eq(ID), eq(0), anyString());
        verifyNoMoreInteractions(proxies);
        verifyNoInteractions(nodes, remote);
    }

    @Test
    void statusUpdateReportsSuccessAfterConfigurationAndStart() {
        configurationWriteSucceeds(1);
        existingProxy(KEY);
        node(true);
        var key = new StreamKey();
        key.setKey(NEW_KEY);
        when(remote.addPushProxy(any())).thenReturn(ResultDTOUtils.success(key));
        when(proxies.updatePushProxyKey(eq(ID), eq(NEW_KEY), anyString())).thenReturn(true);
        when(proxies.updatePushProxyOnlineStatus(eq(ID), eq(1), anyString())).thenReturn(true);

        assertTrue(service.updatePushProxyStatus(ID, 1));

        var order = inOrder(proxies, remote);
        order.verify(proxies).updatePushProxy(configuration(1), anyString());
        order.verify(proxies).get(argThat(dto -> ID.equals(dto.getId())));
        order.verify(remote).addPushProxy(any());
        order.verify(proxies).updatePushProxyKey(eq(ID), eq(NEW_KEY), anyString());
        order.verify(proxies).updatePushProxyOnlineStatus(eq(ID), eq(1), anyString());
        verifyNoMoreInteractions(proxies, remote);
    }

    @Test
    void statusUpdateKeepsEnabledConfigurationWhenNodeIsMissing() {
        configurationWriteSucceeds(1);
        existingProxy(KEY);

        assertFalse(service.updatePushProxyStatus(ID, 1));

        verify(proxies).updatePushProxy(configuration(1), anyString());
        verify(proxies).get(argThat(dto -> ID.equals(dto.getId())));
        verify(nodes).getDTOByServerId(SERVER_ID);
        verifyNoInteractions(remote);
        verifyNoMoreInteractions(proxies);
    }

    @Test
    void statusUpdateKeepsEnabledConfigurationWhenRemoteCreateReturnsNull() {
        configurationWriteSucceeds(1);
        existingProxy(KEY);
        node(true);

        assertFalse(service.updatePushProxyStatus(ID, 1));

        verify(proxies).updatePushProxy(configuration(1), anyString());
        verify(proxies).get(argThat(dto -> ID.equals(dto.getId())));
        verify(remote).addPushProxy(any());
        verifyNoMoreInteractions(proxies, remote);
    }

    @Test
    void statusUpdateKeepsDisabledConfigurationWhenRemoteStopThrows() {
        configurationWriteSucceeds(0);
        existingProxy(KEY);
        node(true);
        when(remote.deletePushProxy(any())).thenThrow(new IllegalStateException("timeout"));

        assertFalse(service.updatePushProxyStatus(ID, 0));

        verify(proxies).updatePushProxy(configuration(0), anyString());
        verifyUnconfirmedStop();
    }

    @Test
    void statusTwoStillPersistsItsValueAndStops() {
        configurationWriteSucceeds(2);
        existingProxy(KEY);
        node(true);
        when(remote.deletePushProxy(any())).thenReturn(ResultDTOUtils.success(deleteFlag("true")));
        when(proxies.updatePushProxyOnlineStatus(eq(ID), eq(0), anyString())).thenReturn(true);

        assertTrue(service.updatePushProxyStatus(ID, 2));

        var order = inOrder(proxies, remote);
        order.verify(proxies).updatePushProxy(configuration(2), anyString());
        order.verify(proxies).get(argThat(dto -> ID.equals(dto.getId())));
        order.verify(remote).deletePushProxy(argThat(request -> KEY.equals(request.getProxyKey())));
        order.verify(proxies).updatePushProxyOnlineStatus(eq(ID), eq(0), anyString());
        verifyNoMoreInteractions(proxies, remote);
    }

    @Test
    void statusUpdateDoesNotAttemptRemoteActionWhenConfigurationWriteFails() {
        when(proxies.updatePushProxy(configuration(1), anyString())).thenReturn(false);

        assertFalse(service.updatePushProxyStatus(ID, 1));

        verify(proxies).updatePushProxy(configuration(1), anyString());
        verifyNoMoreInteractions(proxies);
        verifyNoInteractions(nodes, remote);
    }

    @Test
    void deleteStillRemovesLocalRecordWhenRemoteStopIsUnconfirmed() {
        existingProxy(KEY);
        node(true);
        var request = new PushProxyDTO();
        request.setId(ID);
        when(proxies.deleteAfterStop(ID)).thenReturn(true);

        assertTrue(service.deletePushProxyWithTermination(request));

        var order = inOrder(remote, proxies);
        order.verify(remote).deletePushProxy(argThat(delete -> KEY.equals(delete.getProxyKey())));
        order.verify(proxies).deleteAfterStop(ID);
    }

    private void assertConfirmedStop(String flag) {
        existingProxy(KEY);
        node(true);
        when(remote.deletePushProxy(any())).thenReturn(ResultDTOUtils.success(deleteFlag(flag)));
        when(proxies.updatePushProxyOnlineStatus(eq(ID), eq(0), anyString())).thenReturn(true);

        assertTrue(service.stopPushProxy(ID));

        var order = inOrder(proxies, remote);
        order.verify(proxies).get(argThat(dto -> ID.equals(dto.getId())));
        order.verify(remote).deletePushProxy(argThat(delete -> KEY.equals(delete.getProxyKey())));
        order.verify(proxies).updatePushProxyOnlineStatus(eq(ID), eq(0), anyString());
        verifyNoMoreInteractions(proxies, remote);
    }

    private void assertUnconfirmedStop(ResultDTO<StreamKey.StringDelFlag> result) {
        existingProxy(KEY);
        node(true);
        when(remote.deletePushProxy(any())).thenReturn(result);

        assertFalse(service.stopPushProxy(ID));

        verifyUnconfirmedStop();
    }

    private void verifyUnconfirmedStop() {
        verify(proxies).get(argThat(dto -> ID.equals(dto.getId())));
        verify(remote).deletePushProxy(argThat(delete -> KEY.equals(delete.getProxyKey())));
        verifyNoMoreInteractions(proxies, remote);
    }

    private void existingProxy(String key) {
        var proxy = new PushProxyDTO();
        proxy.setId(ID);
        proxy.setServerId(SERVER_ID);
        proxy.setApp("live");
        proxy.setStream("stream-42");
        proxy.setDstUrl("rtmp://192.0.2.10/live/stream-42");
        proxy.setProxyKey(key);
        proxy.setOnlineStatus(1);
        when(proxies.get(any(PushProxyDTO.class))).thenReturn(proxy);
    }

    private void node(boolean enabled) {
        var node = new MediaNodeDTO();
        node.setEnabled(enabled);
        node.setHost("http://192.0.2.20");
        node.setSecret("synthetic");
        when(nodes.getDTOByServerId(SERVER_ID)).thenReturn(node);
    }

    private void configurationWriteSucceeds(int status) {
        when(proxies.updatePushProxy(configuration(status), anyString())).thenReturn(true);
    }

    private static PushProxyDTO configuration(int status) {
        return argThat(dto -> ID.equals(dto.getId())
            && Integer.valueOf(status).equals(dto.getStatus())
            && dto.getOnlineStatus() == null
            && dto.getProxyKey() == null);
    }

    private static StreamKey.StringDelFlag deleteFlag(String flag) {
        var result = new StreamKey.StringDelFlag();
        result.setFlag(flag);
        return result;
    }
}
