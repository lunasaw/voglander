package io.github.lunasaw.voglander.web.config;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class StockMediaKeepaliveControllerTest {
    private final RecordingNodes nodes = new RecordingNodes();
    private MockMvc mvc;

    @BeforeEach
    void setup() throws Exception {
        nodes.registered.put("zlm-product", registered(1L));
        nodes.registered.put("zlm-shanghai", registered(2L));
        mvc = MockMvcBuilders.standaloneSetup(new StockMediaKeepaliveController(nodes) {
            @Override InetAddress[] shanghaiPeers() throws UnknownHostException {
                return new InetAddress[] {InetAddress.getByName("172.22.0.8"), InetAddress.getByName("fd00::8")};
            }
        }).build();
    }

    @Test
    void commitsOneNativePrimaryBeatBeforeReturningSuccess() throws Exception {
        var result = mvc.perform(beat("zlm-product", "::ffff:127.0.0.1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0)).andReturn();
        assertFalse(result.getRequest().isAsyncStarted());
        assertEquals(1, nodes.updates.size());
        checkUpdate(nodes.updates.get(0), 1L);
    }

    @Test
    void acceptsIpv4AndIpv6PeerOfShanghai() throws Exception {
        mvc.perform(beat("zlm-shanghai", "172.22.0.8")).andExpect(status().isOk());
        mvc.perform(beat("zlm-shanghai", "fd00:0:0:0:0:0:0:8")).andExpect(status().isOk());
        assertEquals(2, nodes.updates.size());
        nodes.updates.forEach(node -> checkUpdate(node, 2L));
    }

    @Test
    void rejectsOtherPeersCrossNodeHeadersUnregisteredAndUnknownIds() throws Exception {
        mvc.perform(beat("zlm-shanghai", "127.0.0.1").header("X-Forwarded-For", "172.22.0.8"))
            .andExpect(status().isForbidden());
        mvc.perform(beat("zlm-product", "172.22.0.8")).andExpect(status().isForbidden());
        mvc.perform(beat("zlm-product", "")).andExpect(status().isForbidden());
        mvc.perform(beat("third-node", "172.22.0.8")).andExpect(status().isForbidden());
        mvc.perform(post(StockMediaKeepaliveController.PATH).contentType("application/json").content("{}"))
            .andExpect(status().isForbidden());
        nodes.registered.remove("zlm-shanghai");
        mvc.perform(beat("zlm-shanghai", "172.22.0.8")).andExpect(status().isForbidden());
        assertTrue(nodes.updates.isEmpty());
    }

    @Test
    void dnsFailureCannotProgressState() throws Exception {
        mvc = MockMvcBuilders.standaloneSetup(new StockMediaKeepaliveController(nodes) {
            @Override InetAddress[] shanghaiPeers() throws UnknownHostException {
                throw new UnknownHostException("isolated fixture");
            }
        }).build();
        mvc.perform(beat("zlm-shanghai", "172.22.0.8")).andExpect(status().isForbidden());
        assertTrue(nodes.updates.isEmpty());
    }

    private static void checkUpdate(MediaNodeDTO node, long id) {
        assertEquals(id, node.getId());
        assertTrue(node.getKeepalive() > 0);
        assertEquals(1, node.getStatus());
        assertNull(node.getServerId());
        assertNull(node.getHost());
    }

    private static class RecordingNodes extends MediaNodeManager {
        private final Map<String, MediaNodeDTO> registered = new HashMap<>();
        private final List<MediaNodeDTO> updates = new ArrayList<>();

        @Override public MediaNodeDTO getDTOByServerId(String id) {
            return registered.get(id);
        }

        @Override public Long updateMediaNode(MediaNodeDTO node) {
            updates.add(node);
            return node.getId();
        }
    }

    private MediaNodeDTO registered(long id) {
        var dto = new MediaNodeDTO();
        dto.setId(id);
        return dto;
    }

    private MockHttpServletRequestBuilder beat(String id, String peer) {
        return post(StockMediaKeepaliveController.PATH).contentType("application/json")
            .content("{\"mediaServerId\":\"" + id + "\",\"data\":{}}").with(request -> {
                request.setRemoteAddr(peer);
                return request;
            });
    }
}
