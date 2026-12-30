package io.github.lunasaw.voglander.service.task;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import io.github.lunasaw.voglander.service.vision.runtime.VisionMacAccess;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTemplateService;
import io.github.lunasaw.voglander.web.ApplicationWeb;

/** Interactive version of the P0 acceptance fixture. The launcher owns this isolated instance. */
@EnabledIfEnvironmentVariable(named = "VOG_VISION_MAC_DEMO", matches = "true")
@SpringBootTest(classes = {ApplicationWeb.class, VisionMpsFixture.Config.class},
    webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT,
    properties = {"server.address=127.0.0.1", "server.port=19818", "token.secret=${MAC_DEMO_JWT}"})
class VisionMacDemo extends VisionMpsFixture {
    @LocalServerPort int port;
    @Autowired VisionTemplateService templates;

    @Test
    void interactive() throws Exception {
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
        Files.createFile(RUN.resolve("ui-ready"));
        var owner = ProcessHandle.of(Long.parseLong(System.getenv("MAC_DEMO_PID"))).orElseThrow();
        while (owner.isAlive() && !Files.exists(RUN.resolve("ui-finished"))) Thread.sleep(400);
    }
}
