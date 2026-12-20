package io.github.lunasaw.voglander.web.config;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import io.github.lunasaw.gbproxy.server.transmit.cmd.ServerCommandSender;
import io.github.lunasaw.sipgateway.core.config.GatewayProperties;
import io.github.lunasaw.sipgateway.core.core.CommandHandlerRegistry;
import io.github.lunasaw.sipgateway.core.web.GatewayDispatchController;
import io.github.lunasaw.sipgateway.gb28181.dto.InviteResponseRequest;
import io.github.lunasaw.sipgateway.gb28181.handler.Gb28181WhitelistHandlers;
import io.github.lunasaw.sipgateway.gb28181.store.InviteContext;
import io.github.lunasaw.sipgateway.gb28181.store.InviteContextStore;
import io.github.lunasaw.sipgateway.gb28181.web.Gb28181InviteResponseController;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.auth.ZlmHookAuthService;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.impl.VoglanderZlmHookServiceImpl;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.manager.manager.StreamProxyManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.filter.RepeatableFilter;
import io.github.lunasaw.voglander.web.filter.TraceFilter;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import io.github.lunasaw.voglander.web.interceptor.impl.SameUrlDataInterceptor;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.api.controller.ZlmApiController;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.hook.controller.ZlmHookController;
import io.github.lunasaw.zlm.node.NodeSupplier;
import io.github.lunasaw.zlm.node.service.NodeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/** In-process CI replay based on the redacted v4 projection. */
@SpringJUnitWebConfig(ExternalApiMockContractTest.Config.class)
@TestPropertySource(properties = {"zlm.enable=true", "zlm.hook-enable=true", "token.header=Authorization"})
class ExternalApiMockContractTest {
    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({ZlmApiController.class, ZlmHookController.class, ZlmRequestBindingConfig.class, ZlmServerConfigAdvice.class,
        ZlmHookAuthService.class, VoglanderZlmHookServiceImpl.class, ZlmFlowReportAdvice.class,
        GatewayDispatchController.class, Gb28181InviteResponseController.class, Gb28181WhitelistHandlers.class,
        ResourcesConfig.class, JwtAuthInterceptor.class, SameUrlDataInterceptor.class, GlobalExceptionHandler.class})
    static class Config {
        @Bean AsyncTaskExecutor zlmTaskExecutor() { return Runnable::run; }

        @Bean GatewayProperties gatewayProperties() {
            var props = new GatewayProperties();
            props.setNodeId("node-lab");
            props.setNodes(Map.of("peer", "http://peer.invalid"));
            return props;
        }

        @Bean CommandHandlerRegistry handlers(ApplicationContext context, GatewayProperties properties) {
            return new CommandHandlerRegistry(context, properties, List.of());
        }
    }

    @MockitoBean NodeService nodes;
    @MockitoBean NodeSupplier supplier;
    @MockitoBean MediaNodeManager media;
    @MockitoBean MediaSessionManager sessions;
    @MockitoBean StreamProxyManager proxies;
    @MockitoBean AuthService auth;
    @MockitoBean RedisCache redis;
    @MockitoBean ServerCommandSender sender;
    @MockitoBean InviteContextStore invites;
    @MockitoBean RestTemplate transport;

    private ExternalApiReplay replay;

    boolean verifyExport() { return false; }

    @BeforeEach
    void setUp(@Autowired WebApplicationContext context) throws Exception {
        replay = new ExternalApiReplay(MockMvcBuilders.webAppContextSetup(context)
            .addFilters(new TraceFilter(), new RepeatableFilter()).build(), verifyExport());
    }

    @Test
    void zlmApi(@TempDir Path temporary) throws Exception {
        var node = replay.body(9147890, 2).toJavaObject(ZlmNode.class);
        when(nodes.getAvailableNode(node.getServerId())).thenReturn(node);
        when(supplier.getNodes()).thenReturn(List.of(node));
        var remote = new SyntheticZlmNode(node, replay.body(9147890, 12).getString("stream"), temporary);
        try (var sdk = mockStatic(ZlmRestService.class, remote)) {
            for (int n = 3; n <= 84; n++) {
                var handler = replay.run(9147890, n);
                remote.checkDispatch(handler);
            }
            remote.checkFinalState();
        }
        verify(proxies).addStreamProxy(argThat(dto -> "live".equals(dto.getApp())
            && "qa".equals(dto.getStream()) && "qa".equals(dto.getProxyKey())), anyString());
        verify(nodes, times(81)).getAvailableNode(node.getServerId());
        verify(supplier).getNodes();
        replay.verify(82, 82, 307);
    }

    @Test
    void zlmCallbacks() throws Exception {
        for (int n = 1; n <= 6; n++) replay.run(9147860, n);
        for (int n = 3; n <= 20; n++) replay.run(9147891, n);
        String id = replay.body(9147891, 2).getString("serverId");
        verify(media).updateNodeOffline(id);
        verify(media).saveOrUpdateNodeStatus(eq(id), isNull(), anyLong(), isNull(), isNull());
        verify(media).saveOrUpdateNodeStatus(eq(id), eq("synthetic"), anyLong(), contains("19192"), eq(id));
        verify(sessions).getByStreamId("qa");
        verify(proxies).get(argThat(dto -> "live".equals(dto.getApp()) && "qa".equals(dto.getStream())));
        replay.verify(24, 18, 81);
    }

    @Test
    void gateway() throws Exception {
        for (int n = 2; n <= 4; n++) replay.run(9147889, n);
        verifyNoInteractions(sender, transport);

        var query = replay.body(9148020, 3);
        long start = query.getJSONObject("payload").getLongValue("startTime");
        long end = query.getJSONObject("payload").getLongValue("endTime");
        String device = query.getString("deviceId");
        when(sender.deviceRecordInfoQuery(device, start, end)).thenReturn("mock-correlation");
        var invite = replay.body(9148020, 4);
        when(invites.find(invite.getString("callId"))).thenReturn(new InviteContext("peer", "mock-invite"));
        for (int n = 2; n <= 5; n++) replay.run(9148020, n);

        verify(sender).deviceRecordInfoQuery(device, start, end);
        var forwarded = ArgumentCaptor.forClass(InviteResponseRequest.class);
        verify(transport).postForObject(eq("http://peer.invalid/gateway/gb28181/invite/response"),
            forwarded.capture(), eq(Void.class));
        assertEquals(invite.getString("callId"), forwarded.getValue().getCallId());
        assertEquals(invite.getInteger("statusCode"), forwarded.getValue().getStatusCode());
        assertEquals(invite.getString("sdp"), forwarded.getValue().getSdp());
        verifyNoMoreInteractions(transport, sender);
        verify(invites, never()).remove(anyString());
        replay.verify(7, 3, 17);
    }
}
