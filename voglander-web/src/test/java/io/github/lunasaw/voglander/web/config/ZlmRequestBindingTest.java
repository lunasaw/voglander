package io.github.lunasaw.voglander.web.config;

import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.api.controller.ZlmApiController;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.entity.StreamFfmpegItem;
import io.github.lunasaw.zlm.entity.StreamPusherItem;
import io.github.lunasaw.zlm.hook.service.ZlmHookService;
import io.github.lunasaw.zlm.node.NodeSupplier;
import io.github.lunasaw.zlm.node.service.NodeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringJUnitWebConfig(ZlmRequestBindingTest.MvcConfig.class)
@TestPropertySource(properties = "zlm.enable=true")
class ZlmRequestBindingTest {

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({ZlmApiController.class, ZlmRequestBindingConfig.class})
    static class MvcConfig {
    }

    private static final String HOST = "http://127.0.0.1:19192";
    private static final String SECRET = "synthetic";

    @MockitoBean
    NodeService nodeService;
    @MockitoBean
    NodeSupplier nodeSupplier;
    @MockitoBean
    ZlmHookService hookService;

    private MockMvc mvc;

    @BeforeEach
    void setup(@Autowired WebApplicationContext context) {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        ZlmNode node = new ZlmNode();
        node.setHost(HOST);
        node.setSecret(SECRET);
        when(nodeService.selectNode()).thenReturn(node);
    }

    @Test
    void forwardsFfmpegOptionsToSdk() throws Exception {
        try (var sdk = mockStatic(ZlmRestService.class)) {
            mvc.perform(post("/zlm/api/ffmpeg/add").contentType(MediaType.APPLICATION_JSON).content("""
                {"key":"qa","srcUrl":"rtsp://127.0.0.1/qa","dstUrl":"rtmp://127.0.0.1/qa",
                 "timeoutMs":1000,"enableHls":false,"enableMp4":true,"ffmpegCmdKey":"test"}
                """)).andExpect(status().isOk());

            var captor = ArgumentCaptor.forClass(StreamFfmpegItem.class);
            sdk.verify(() -> ZlmRestService.addFFmpegSource(eq(HOST), eq(SECRET), captor.capture()));
            assertThat(captor.getValue()).extracting("key", "srcUrl", "dstUrl", "timeoutMs",
                "enableHls", "enableMp4", "ffmpegCmdKey").containsExactly(
                "qa", "rtsp://127.0.0.1/qa", "rtmp://127.0.0.1/qa", 1000, false, true, "test");
        }
    }

    @Test
    void forwardsPusherVirtualHostAndOptionsToSdk() throws Exception {
        try (var sdk = mockStatic(ZlmRestService.class)) {
            mvc.perform(post("/zlm/api/pusher/add").contentType(MediaType.APPLICATION_JSON).content("""
                {"key":"qa","vhost":"__defaultVhost__","schema":"rtsp","app":"live","stream":"qa",
                 "dstUrl":"rtmp://127.0.0.1/qa","timeoutSec":1,"retryCount":2,"rtpType":0}
                """)).andExpect(status().isOk());

            var captor = ArgumentCaptor.forClass(StreamPusherItem.class);
            sdk.verify(() -> ZlmRestService.addStreamPusherProxy(eq(HOST), eq(SECRET), captor.capture()));
            assertThat(captor.getValue().getVHost()).isEqualTo("__defaultVhost__");
            assertThat(captor.getValue()).extracting("key", "schema", "app", "stream", "dstUrl",
                "timeoutSec", "retryCount", "rtpType").containsExactly(
                "qa", "rtsp", "live", "qa", "rtmp://127.0.0.1/qa", 1, 2, 0);
        }
    }

    @Test
    void forwardsOptionalSessionFiltersInSdkOrder() throws Exception {
        try (var sdk = mockStatic(ZlmRestService.class)) {
            mvc.perform(get("/zlm/api/session/list")).andExpect(status().isOk());
            sdk.verify(() -> ZlmRestService.getAllSession(HOST, SECRET, null, null));
            mvc.perform(get("/zlm/api/session/list").param("localPort", "8080").param("peerIp", "127.0.0.1"))
                .andExpect(status().isOk());
            sdk.verify(() -> ZlmRestService.getAllSession(HOST, SECRET, "8080", "127.0.0.1"));
        }
    }

    @Test
    void malformedJsonNeverCallsSdk() throws Exception {
        try (var sdk = mockStatic(ZlmRestService.class)) {
            mvc.perform(post("/zlm/api/ffmpeg/add").contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isBadRequest());
            sdk.verifyNoInteractions();
        }
    }
}
