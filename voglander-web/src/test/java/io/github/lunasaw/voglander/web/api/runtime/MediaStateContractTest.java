package io.github.lunasaw.voglander.web.api.runtime;

import com.alibaba.fastjson2.JSON;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.BooleanNode;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.StreamProxyDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.manager.manager.StreamProxyManager;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.service.live.LiveSessionInfo;
import io.github.lunasaw.voglander.service.live.MediaPlayService;
import io.github.lunasaw.voglander.service.live.RedisLiveStreamRegistry;
import io.github.lunasaw.voglander.service.live.impl.MediaPlayServiceImpl;
import io.github.lunasaw.voglander.service.stream.ProxyPlaybackService;
import io.github.lunasaw.voglander.web.api.live.assembler.LiveWebAssembler;
import io.github.lunasaw.voglander.web.api.live.controller.LivePlayController;
import io.github.lunasaw.voglander.web.api.zlm.ProxyPlaybackController;
import io.github.lunasaw.voglander.web.config.StockMediaKeepaliveController;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.entity.PlayUrl;
import io.github.lunasaw.zlm.entity.ServerResponse;
import io.github.lunasaw.zlm.node.service.NodeService;
import java.io.ByteArrayOutputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.OverridingClassLoader;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.*;

class MediaStateContractTest {
    private static final String HOST = "http://media.invalid";
    private static final String SERVER = "qa-media";

    @Test
    void stockKeepaliveUpdatesOnlyTheRegisteredLoopbackPeer() throws Exception {
        var nodes = mock(MediaNodeManager.class);
        var node = new MediaNodeDTO();
        node.setId(1L);
        when(nodes.getDTOByServerId("zlm-product")).thenReturn(node);
        var http = new StateContract(new StockMediaKeepaliveController(nodes));
        assertEquals(1, http.call("stock-1").size());
        verifyNoInteractions(nodes);
        assertEquals(1, http.call("stock-2").size());
        var written = ArgumentCaptor.forClass(MediaNodeDTO.class);
        verify(nodes).getDTOByServerId("zlm-product");
        verify(nodes).updateMediaNode(written.capture());
        assertEquals(node.getId(), written.getValue().getId());
        assertEquals(1, written.getValue().getStatus());
        assertTrue(written.getValue().getKeepalive() > 0);
        assertEquals(1, http.call("stock-3").size());
        verifyNoMoreInteractions(nodes);
        http.order("stock", 1, 2, 3);
    }

    @Test
    void acceptedControlsIssueOneMatchingCommandEach() throws Exception {
        var proxies = mock(StreamProxyManager.class);
        var nodes = mock(MediaNodeManager.class);
        var node = new MediaNodeDTO();
        node.setHost(HOST);
        node.setEnabled(true);
        node.setSecret("fixture");
        when(nodes.getDTOByServerId(SERVER)).thenReturn(node);
        var proxy = new StreamProxyDTO();
        proxy.setStatus(1);
        proxy.setServerId(SERVER);
        proxy.setUrl("rtsp://source.invalid/live/qa");
        proxy.setApp("live");
        proxy.setStream("qa");
        proxy.setProxyKey("__defaultVhost__/live/qa");
        when(proxies.getById(7L)).thenReturn(proxy);

        var http = StateContract.business(new ProxyPlaybackController(new ProxyPlaybackService(proxies, nodes)));
        http.bind("medProxy", "7");
        record Command(String path, JsonNode fields) {}
        var sent = new ArrayList<Command>();
        String pause = "/index/api/pauseStream", seek = "/index/api/seekStream", speed = "/index/api/setStreamSpeed";
        try (var zlm = mockStatic(ZlmRestService.class)) {
            zlm.when(() -> ZlmRestService.getApiList(HOST, "fixture"))
                .thenReturn(ServerResponse.success(List.of(pause, seek, speed)));
            zlm.when(() -> ZlmRestService.doApiJson(eq(HOST), eq("fixture"), anyString(), anyString())).thenAnswer(i -> {
                sent.add(new Command(i.getArgument(2), new ObjectMapper().readTree(i.getArgument(3, String.class))));
                return JSON.toJSONString(ServerResponse.success(true));
            });
            var actions = http.call("proxy-12").requiredAt("/data/actions");
            var supported = new HashSet<String>();
            actions.forEach(action -> supported.add(action.textValue()));
            assertEquals(Set.of("PAUSE", "RESUME", "SEEK", "SPEED"), supported);
            assertEquals(4, actions.size());
            assertTrue(sent.isEmpty());
            for (int i = 0; i < 4; i++) {
                assertTrue(http.call("proxy-" + (i + 13)).required("data").booleanValue());
                assertEquals(i + 1, sent.size());
                assertEquals(List.of(pause, pause, seek, speed).get(i), sent.get(i).path());
                var fields = sent.get(i).fields();
                assertEquals(4, fields.size());
                assertEquals("__defaultVhost__", fields.required("vhost").textValue());
                assertEquals("live", fields.required("app").textValue());
                assertEquals("qa", fields.required("stream").textValue());
                switch (i) {
                    case 0, 1 -> assertEquals(BooleanNode.valueOf(i == 0), fields.required("pause"));
                    case 2 -> assertEquals(45, fields.required("position").numberValue());
                    case 3 -> assertEquals(2.0, fields.required("speed").numberValue());
                }
            }
            http.order("proxy", 12, 13, 14, 15, 16);
        }
    }

    // WHEP is static final. Initialize only this test's copy of the candidate with an in-process transport.
    private static MediaPlayService mediaService(HttpClient transport) throws Exception {
        String type = MediaPlayServiceImpl.class.getName();
        var loader = new OverridingClassLoader(MediaPlayServiceImpl.class.getClassLoader()) {
            @Override
            protected boolean isEligibleForOverriding(String name) {
                return name.equals(type) || name.startsWith(type + "$");
            }
        };
        try (var factory = mockStatic(HttpClient.class)) {
            var builder = mock(HttpClient.Builder.class, RETURNS_SELF);
            when(builder.build()).thenReturn(transport);
            factory.when(HttpClient::newBuilder).thenReturn(builder);
            var service = (MediaPlayService) Class.forName(type, true, loader).getConstructor().newInstance();
            assertSame(transport, getField(service, "WHEP"));
            return service;
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void renewBothKeysAndNegotiateForThisLiveSession() throws Exception {
        String stream = "qa_stream", session = "live:session:" + stream, refs = "live:refcount:" + stream;
        var urls = new PlayUrl();
        urls.setRtsp("rtsp://127.0.0.1:554/rtp/" + stream);
        var active = new LiveSessionInfo();
        active.setStatus(1);
        active.setCallId("qa-call");
        active.setNodeServerId(SERVER);
        active.setPlayUrlsJson(JSON.toJSONString(urls));
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(session)).thenReturn(JSON.toJSONString(active));
        when(values.get(refs)).thenReturn("1");
        var registry = new RedisLiveStreamRegistry();
        setField(registry, "stringRedisTemplate", redis);
        var lock = mock(RedisLockUtil.class);
        when(lock.generateLockValue()).thenReturn("owner");
        when(lock.tryLock("live:lock:" + stream, "owner", 20, 3)).thenReturn(true);
        var node = new ZlmNode();
        node.setHost(HOST);
        node.setEnabled(true);
        var nodes = mock(NodeService.class);
        when(nodes.getAvailableNode(SERVER)).thenReturn(node);
        var transport = mock(HttpClient.class);
        var service = mediaService(transport);
        setField(service, "nodeService", nodes);
        setField(service, "mediaSessionManager", mock(MediaSessionManager.class));
        setField(service, "liveStreamRegistry", registry);
        setField(service, "stringRedisTemplate", redis);
        setField(service, "redisLockUtil", lock);
        var controller = new LivePlayController();
        setField(controller, "mediaPlayService", service);
        setField(controller, "liveWebAssembler", new LiveWebAssembler());
        var http = StateContract.business(controller);
        http.bind("gbStream", stream);

        var original = http.call("live-3").required("data");
        assertEquals(stream, original.required("streamId").textValue());
        assertEquals(active.getCallId(), original.required("callId").textValue());
        assertEquals(1, original.required("refCount").numberValue());
        assertEquals(1, original.required("status").numberValue());
        assertEquals(urls.getRtsp(), original.requiredAt("/playUrls/rtsp").textValue());
        var kept = http.call("live-7");
        assertTrue(kept.required("data").booleanValue());
        assertEquals("操作成功", kept.required("msg").textValue());
        var script = ArgumentCaptor.forClass(RedisScript.class);
        String captures = "live:acquire:" + stream + ":captures-v1";
        verify(redis).execute(script.capture(), eq(List.of(session, refs, captures, captures + ":cursor")), eq("3600"));
        String lua = script.getValue().getScriptAsString();
        assertTrue(lua.contains("redis.call('EXPIRE', KEYS[1], ARGV[1])"));
        assertTrue(lua.contains("redis.call('EXPIRE', KEYS[2], ARGV[1])"));
        verify(redis).delete("live:pending_close:" + stream);
        verify(lock).unLock("live:lock:" + stream, "owner");
        assertEquals(original, http.call("live-3").required("data"));

        String answer = http.step("live-8").required("answer").textValue();
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(201);
        when(response.body()).thenReturn(answer);
        doReturn(response).when(transport).send(any(), any());
        assertEquals(answer, http.call("live-8").required("data").textValue());
        var sent = ArgumentCaptor.forClass(HttpRequest.class);
        verify(transport).send(sent.capture(), any());
        verifyNoMoreInteractions(transport);
        var request = sent.getValue();
        assertEquals("POST", request.method());
        assertEquals(HOST + "/index/api/whep?app=rtp&stream=" + stream, request.uri().toString());
        assertEquals("application/sdp", request.headers().firstValue("Content-Type").orElseThrow());
        assertEquals(http.requestData("live-8").required("sdp").textValue(), offer(request));
        assertEquals(original, http.call("live-3").required("data"));
        verify(redis, atLeastOnce()).opsForValue();
        verify(values, atLeastOnce()).get(session);
        verify(values, atLeastOnce()).get(refs);
        verifyNoMoreInteractions(redis, values);
        http.order("live", 3, 7, 3, 8, 3);
    }

    private static String offer(HttpRequest request) {
        var bytes = new ByteArrayOutputStream();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            public void onNext(ByteBuffer buffer) { while (buffer.hasRemaining()) bytes.write(buffer.get()); }
            public void onError(Throwable error) { fail(error); }
            public void onComplete() {}
        });
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
