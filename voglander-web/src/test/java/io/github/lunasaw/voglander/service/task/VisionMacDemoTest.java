package io.github.lunasaw.voglander.service.task;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import io.github.lunasaw.voglander.service.live.EmbeddedZlmService;
import io.github.lunasaw.voglander.service.vision.runtime.VisionMacAccess;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTemplateService;
import io.github.lunasaw.voglander.web.ApplicationWeb;

/** The offline check covers lifecycle only. The interactive fixture needs an explicitly selected Mac session. */
class VisionMacDemoTest {
    @TempDir Path directory;

    @Test
    void signalsReadyUntilStopped() throws Exception {
        var session = new FutureTask<Void>(() -> {
            signalAndWait(directory, ProcessHandle.current());
            return null;
        });
        var thread = new Thread(session, "demo-handshake");
        thread.setDaemon(true);
        thread.start();
        try {
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> Files.isRegularFile(directory.resolve("ui-ready")));
            assertFalse(session.isDone());
        } finally {
            Files.createFile(directory.resolve("ui-finished"));
            session.get(5, TimeUnit.SECONDS);
        }
        assertFalse(Files.exists(directory.resolve("ui-ready")));
    }

    @Test
    void requiresAHealthyEmbeddedNode() {
        var starting = new EmbeddedZlmService.Status(true, 0, "macos-arm64", true, "STARTING", null);
        var running = new EmbeddedZlmService.Status(true, 0, "macos-arm64", true, "RUNNING", null);
        var failed = new EmbeddedZlmService.Status(true, 0, "macos-arm64", true, "FAILED", "PORT_IN_USE");
        assertFalse(mediaReady(starting));
        assertTrue(mediaReady(running));
        assertTrue(assertThrows(IllegalStateException.class, () -> mediaReady(failed)).getMessage().contains("PORT_IN_USE"));
    }

    private static boolean mediaReady(EmbeddedZlmService.Status status) {
        if (!status.enabled() || !status.supported() || "FAILED".equals(status.state())) {
            throw new IllegalStateException("内置 ZLM 未就绪 " + status.state() + " " + status.reason());
        }
        return "RUNNING".equals(status.state());
    }

    private static void signalAndWait(Path directory, ProcessHandle owner) throws Exception {
        var ready = Files.createFile(directory.resolve("ui-ready"));
        try {
            while (owner.isAlive() && !Files.exists(directory.resolve("ui-finished"))) Thread.sleep(400);
        } finally {
            Files.deleteIfExists(ready);
        }
    }

    @EnabledIfEnvironmentVariable(named = "VOG_VISION_MAC_DEMO", matches = "true")
    @SpringBootTest(classes = {ApplicationWeb.class, VisionMpsFixture.Config.class},
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT,
        properties = {"server.address=127.0.0.1", "server.port=19818", "token.secret=${MAC_DEMO_JWT}",
            "zlm.hook-enable=true", "local.zlm.embedded.auto-start=true", "local.zlm.embedded.lan-ip=127.0.0.1",
            "local.zlm.secret=${MAC_DEMO_ZLM_SECRET}"})
    static class InteractiveIT extends VisionMpsFixture {
        @LocalServerPort int port;
        @Autowired VisionTemplateService templates;
        @Autowired EmbeddedZlmService media;

        @Test
        void interactive() throws Exception {
            Awaitility.await().atMost(Duration.ofSeconds(25)).until(() -> mediaReady(media.read()));
            var camera = prepareCamera();
            assertEquals(19818, port);
            var input = RUN.resolve("ui-input");
            String password = Files.readString(input);
            Files.delete(input);
            String release = VisionMacAccess.setup(db, templates, ACTOR, camera.getString("deviceId"),
                camera.getString("channelId"), password);
            assertEquals(1, templates.channels(ACTOR, release).size());
            assertTrue(templates.canEnter(ACTOR + 1));
            assertFalse(templates.canEnter(ACTOR + 2));
            var owner = ProcessHandle.of(Long.parseLong(System.getenv("MAC_DEMO_PID"))).orElseThrow();
            signalAndWait(RUN, owner);
        }
    }
}
