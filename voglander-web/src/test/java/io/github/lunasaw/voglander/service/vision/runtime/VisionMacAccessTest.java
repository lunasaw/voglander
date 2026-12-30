package io.github.lunasaw.voglander.service.vision.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import io.github.lunasaw.voglander.common.util.PasswordUtils;

class VisionMacAccessTest extends VisionPipelineContractSupport {
    @Autowired VisionTemplateService templates;

    @Test
    void preparesOnlyTheSingleCameraAndItsTwoGrants() {
        db.update("INSERT INTO tb_user(id,username,password) VALUES (31,'mps-observer','unused')");
        db.update("INSERT INTO tb_role(id,role_name) VALUES (31,'mps-capture')");
        db.update("INSERT INTO tb_user_role(user_id,role_id) VALUES (31,31)");
        db.update("""
            INSERT INTO tb_role_menu(role_id,menu_id) SELECT 31,min(id) FROM tb_menu
            WHERE status=1 AND permission IN ('Device:Device:Query','Device:Cmd:Live','Image:Collection:Create')
            GROUP BY permission
            """);
        db.update("INSERT INTO tb_device(device_id,name,status,ip,port,server_ip) VALUES ('D1','MPS Camera',1,'127.0.0.1',12345,'127.0.0.1')");
        db.update("INSERT INTO tb_device_channel(device_id,channel_id,status,name) VALUES ('D1','C1',1,'MPS stream')");
        String password = UUID.randomUUID().toString();
        String release = VisionMacAccess.setup(db, templates, 31, "D1", "C1", password);
        for (String name : new String[]{"admin", "mps-observer", "mps-reviewer", "mps-outside"}) {
            assertTrue(PasswordUtils.matches(password, db.queryForObject("SELECT password FROM tb_user WHERE username=?", String.class, name)));
        }
        assertEquals(2, templates.grants(1, release).size());
        assertEquals("C1", templates.channels(31, release).get(0).channelId());
        assertTrue(templates.list(31).items().get(0).canUse());
        assertFalse(templates.list(31).items().get(0).canReview());
        assertTrue(templates.list(32).items().get(0).canReview());
        assertFalse(templates.list(32).items().get(0).canUse());
        assertFalse(templates.canEnter(33));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM tb_vision_pipeline_task", Integer.class));
    }
}
