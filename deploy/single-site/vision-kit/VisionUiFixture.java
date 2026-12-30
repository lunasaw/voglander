package io.github.lunasaw.voglander.service.task;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import io.github.lunasaw.voglander.common.util.PasswordUtils;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager.Grant;
import io.github.lunasaw.voglander.service.vision.runtime.VisionTemplateService;
import io.github.lunasaw.voglander.web.ApplicationWeb;

/** Interactive version of the P0 acceptance fixture. The launcher owns this isolated instance. */
@SpringBootTest(classes = {ApplicationWeb.class, VisionMpsFixture.Config.class},
    webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT,
    properties = {"server.address=127.0.0.1", "server.port=${KIT_API_PORT}"})
class VisionUiFixture extends VisionMpsFixture {
    @LocalServerPort int port;
    @Autowired VisionTemplateService templates;

    @Test
    void ui() throws Exception {
        var camera = prepareCamera();
        assertEquals(Integer.parseInt(System.getenv("KIT_API_PORT")), port);
        var input = RUN.resolve("ui-input");
        String hash = PasswordUtils.encode(Files.readString(input));
        Files.delete(input);
        assertEquals(1, db.update("UPDATE tb_user SET password=? WHERE id=1 AND username='admin'", hash));
        assertEquals(1, db.update("UPDATE tb_user SET password=?,nickname='值班操作员' WHERE id=?", hash, ACTOR));
        assertEquals(1, db.update("INSERT INTO tb_user(id,username,password,nickname) VALUES (?,?,?,?)",
            ACTOR + 1, "mps-reviewer", hash, "证据复核员"));
        assertEquals(1, db.update("INSERT INTO tb_user(id,username,password,nickname) VALUES (?,?,?,?)",
            ACTOR + 2, "mps-outside", hash, "普通用户"));
        if ("ui".equals(System.getenv("KIT_MODE"))) {
            String release = templates.publish(1).releaseId();
            String device = camera.getString("deviceId");
            String channel = camera.getString("channelId");
            templates.assign(1, release, new Grant(ACTOR, device, channel, true, false));
            templates.assign(1, release, new Grant(ACTOR + 1, device, channel, false, true));
        }
        Files.writeString(RUN.resolve("ui-ready"), String.valueOf(port));
        while (!Files.exists(RUN.resolve("ui-finished"))) Thread.sleep(400);
    }
}
