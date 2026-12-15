package io.github.lunasaw.voglander.intergration.wrapper.gb28181.talk;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.live.controller.GbTalkController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class GbTalkContractTest {
    private static final String DEVICE = "34020000001320000011";
    private static final String ROUTE = "/api/v1/live/talk";
    private final List<Integer> ports = new ArrayList<>();
    private final List<String> closed = new ArrayList<>();
    private boolean refuse;
    private GbTalkService talk;
    private MockMvc mvc;

    private static String channel(int index) {
        return "3402000000132" + (1000000 + index);
    }

    @BeforeEach
    void setup() throws Exception {
        var loop = (Inet4Address) InetAddress.getByName("127.0.0.1");
        var commands = new GbTalkService.Signaling() {
            public String invite(String device, String channel, String ip, int port, String ssrc, boolean duplex) {
                ports.add(port);
                return refuse ? null : "call-" + ports.size();
            }

            public void bye(String id) {
                closed.add(id);
            }
        };
        String enabled = IntStream.range(0, 13).mapToObj(i -> DEVICE + "/" + channel(i)).collect(Collectors.joining(","));
        talk = new GbTalkService(commands, (device, channel) -> loop, enabled, "127.0.0.1", "127.0.0.1");
        var auth = mock(AuthenticatedUserResolver.class);
        for (long id = 1; id <= 3; id++) {
            var actor = new UserDTO();
            actor.setId(id);
            actor.setPermissions(id < 3 ? List.of("Device:Cmd:Broadcast") : List.of());
            when(auth.resolveBearer("actor-" + id)).thenReturn(actor);
        }
        mvc = MockMvcBuilders.standaloneSetup(new GbTalkController(talk, auth)).build();
    }

    @AfterEach
    void cleanup() {
        talk.shutdown();
    }

    private MockHttpServletRequestBuilder start(int index) {
        return post(ROUTE).contentType("application/json")
            .content(JSON.toJSONBytes(new GbTalkController.Target(DEVICE, channel(index), false)));
    }

    private void rejects(MockHttpServletRequestBuilder request, int actor, int status, String message) throws Exception {
        var result = mvc.perform(request.header("Authorization", "actor-" + actor)).andReturn().getResponse();
        assertEquals(status, result.getStatus());
        var body = JSON.parseObject(result.getContentAsByteArray());
        assertEquals(status, body.getIntValue("code"));
        assertEquals(message, body.getString("msg"));
        assertFalse(body.containsKey("data"));
    }

    private void reusable(int port) throws Exception {
        try (var socket = new DatagramSocket(new InetSocketAddress("127.0.0.1", port))) {
            assertEquals(port, socket.getLocalPort());
        }
    }

    @Test
    void permissionAndOwnerChecksPrecedeAudioAndClose() throws Exception {
        rejects(start(0), 3, 403, "没有语音喊话权限");
        rejects(start(13), 1, 422, "此通道未启用国标语音喊话");
        assertTrue(ports.isEmpty());
        var response = mvc.perform(start(0).header("Authorization", "actor-1")).andReturn().getResponse();
        assertEquals(200, response.getStatus());
        var data = JSON.parseObject(response.getContentAsByteArray()).getJSONObject("data");
        assertEquals("negotiating", data.getString("state"));
        String path = ROUTE + "/" + data.getString("id");
        rejects(start(0), 2, 409, "该通道正在喊话");
        rejects(get(path), 2, 404, "喊话会话已关闭或不存在");
        rejects(delete(path), 2, 404, "喊话会话已关闭或不存在");
        rejects(post(path + "/audio").contentType("application/octet-stream").content(new byte[320]), 1, 409, "尚未协商音频");
        rejects(post(path + "/audio").contentType("application/octet-stream").content(new byte[1601]), 1, 413, "音频块过大");
        assertTrue(closed.isEmpty());
        assertEquals(204, mvc.perform(delete(path).header("Authorization", "actor-1")).andReturn().getResponse().getStatus());
        rejects(delete(path), 1, 404, "喊话会话已关闭或不存在");
        assertEquals(List.of("call-1"), closed);
        reusable(ports.get(0));
    }

    @Test
    void fullTakesPrecedenceOverDuplicateAndReleaseRestoresCapacity() throws Exception {
        var first = talk.start(DEVICE, channel(0), "1", false);
        for (int i = 1; i < 12; i++) talk.start(DEVICE, channel(i), "1", false);
        rejects(start(0), 1, 429, "喊话席位已满");
        rejects(start(12), 2, 429, "喊话席位已满");
        assertEquals(12, ports.size());
        talk.stop(first.id(), "1");
        reusable(ports.get(0));
        talk.start(DEVICE, channel(12), "1", false);
        talk.deviceOffline(DEVICE);
        assertEquals(13, closed.size());
        assertEquals(13, closed.stream().distinct().count());
    }

    @Test
    void signalRefusalLeavesNoPortOrSeat() throws Exception {
        refuse = true;
        rejects(start(0), 1, 502, "国标设备喊话信令未发出");
        reusable(ports.get(0));
        assertTrue(closed.isEmpty());
        refuse = false;
        talk.start(DEVICE, channel(0), "1", false);
        assertEquals(2, ports.size());
    }

    @Test
    void actualNegotiationDeadlineClosesOnceAndLateAnswerIsRetired() throws Exception {
        var view = talk.start(DEVICE, channel(0), "1", false);
        Thread.sleep(Math.max(1, view.expiresAt() - System.currentTimeMillis() + 25));
        rejects(get(ROUTE + "/" + view.id()), 1, 410, "喊话会话已超时");
        var missing = assertThrows(ResponseStatusException.class, () -> talk.status(view.id(), "1"));
        assertEquals(404, missing.getStatusCode().value());
        assertEquals(List.of("call-1"), closed);
        reusable(ports.get(0));
        assertTrue(talk.inviteOk("call-1", DEVICE, ""));
        assertTrue(talk.inviteOk("call-1", DEVICE, ""));
        assertEquals(List.of("call-1", "call-1"), closed);
        talk.start(DEVICE, channel(0), "1", false);
    }
}
