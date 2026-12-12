package io.github.lunasaw.voglander.service.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.web.api.live.controller.CloudRecordingController;
import io.github.lunasaw.voglander.web.api.pubcheck.HealthCheckController;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;

class CloudRecordingHttpStatusTest {
    private static final String ROOT = "/api/v1/cloud-recordings";
    private static final String DEVICE = "34020000001320000011";
    private static final String CHANNEL = "34020000001320000001";
    private static final String OTHER = "34020000001320000002";
    private static final String PREFIX = "gb_live_" + DEVICE + "_" + CHANNEL + "/2026-12-03/2026-12-03-17-00-";

    @TempDir Path archive;

    // Register explicitly so this test MVC configuration is never component-scanned by ApplicationWeb.
    @EnableWebMvc
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    @Import({CloudRecordingController.class, ControllerExceptionLogAspect.class, GlobalExceptionHandler.class,
        HealthCheckController.class})
    static class Web {
        @Bean
        CloudRecordingService recordings(@Value("${test.archive}") String path) {
            return new CloudRecordingService(Path.of(path), ZoneOffset.UTC, "synthetic-test-only".repeat(2), 60);
        }
    }

    @Test
    void controllerIsOffByDefault() {
        try (var context = context(false)) {
            assertTrue(context.getBeansOfType(CloudRecordingController.class).isEmpty());
        }
    }

    @ParameterizedTest
    @CsvSource({"list,0", "timeline,604800001"})
    void invalidWindowHasFixedHttpError(String action, String end) throws Exception {
        assertRejected(get(ROOT + "/" + action).param("deviceId", DEVICE).param("channelId", CHANNEL)
            .param("from", "0").param("to", end), 400, "无效的录像日期或设备");
    }

    @ParameterizedTest
    @ValueSource(strings = {"channel", "device", "missing"})
    void crossChannelCrossDeviceAndMissingClipsAreIndistinguishable(String scenario) throws Exception {
        writeClip("00");
        assertRejected(grant("device".equals(scenario) ? OTHER : DEVICE, "channel".equals(scenario) ? OTHER : CHANNEL,
            key("missing".equals(scenario) ? "07" : "00")), 404, "录像不存在或不属于该通道");
    }

    @Test
    void ticketIsScopedToOneClipAndRangeAndEmpty404RemainIntact() throws Exception {
        writeClip("00");
        writeClip("07");
        try (var context = context(true)) {
            var mvc = webAppContextSetup(context).build();
            var grant = mvc.perform(grant(DEVICE, CHANNEL, key("00"))).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse();
            var ticket = JSON.parseObject(grant.getContentAsByteArray()).getJSONObject("data").getString("ticket");
            String file = ROOT + "/file/" + key("00");
            mvc.perform(get(file).param("ticket", ticket)).andExpect(status().isOk())
                .andExpect(content().string("12345678")).andExpect(header().string("Cache-Control", "no-store"));
            mvc.perform(get(file).param("ticket", ticket).header("Range", "bytes=1-3"))
                .andExpect(status().isPartialContent()).andExpect(header().string("Content-Range", "bytes 1-3/8"))
                .andExpect(content().string("234"));
            mvc.perform(get(file)).andExpect(status().isNotFound()).andExpect(content().string(""))
                .andExpect(header().string("Cache-Control", "no-store"));
            mvc.perform(get(ROOT + "/file/" + key("07")).param("ticket", ticket))
                .andExpect(status().isNotFound()).andExpect(content().string(""))
                .andExpect(header().string("Cache-Control", "no-store"));
        }
    }

    private void assertRejected(RequestBuilder request, int expected, String reason) throws Exception {
        try (var context = context(true)) {
            var response = webAppContextSetup(context).build().perform(request).andExpect(status().is(expected))
                .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse();
            assertEquals(Map.of("code", expected, "msg", reason), JSON.parseObject(response.getContentAsByteArray()));
        }
    }

    private AnnotationConfigWebApplicationContext context(boolean enabled) {
        var context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        var properties = new java.util.HashMap<String, Object>();
        if (enabled) properties.put("voglander.cloud-recordings.enabled", "true");
        properties.put("test.archive", archive.toString());
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("isolated", properties));
        context.register(Web.class);
        context.refresh();
        assertTrue(AopUtils.isAopProxy(context.getBean(HealthCheckController.class)));
        return context;
    }

    private static RequestBuilder grant(String device, String channel, String key) {
        return post(ROOT + "/grant").contentType(MediaType.APPLICATION_JSON)
            .content(JSONObject.of("deviceId", device, "channelId", channel, "key", key).toJSONString());
    }

    private void writeClip(String second) throws Exception {
        Path file = archive.resolve("record/rtp/" + PREFIX + second + "-0.mp4");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "12345678");
    }

    private static String key(String second) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString((PREFIX + second + "-0.mp4")
            .getBytes(StandardCharsets.US_ASCII));
    }
}
