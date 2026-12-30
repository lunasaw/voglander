package io.github.lunasaw.voglander.service.vision.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.springframework.jdbc.core.JdbcTemplate;

import io.github.lunasaw.voglander.common.util.PasswordUtils;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager.Grant;

/** Called only after the isolated fixture verifies the database and its active stream. */
public final class VisionMacAccess {
    private VisionMacAccess() {}

    public static String setup(JdbcTemplate db, VisionTemplateService templates, long actor, String device,
                               String channel, String password) {
        String hash = PasswordUtils.encode(password);
        assertEquals(1, db.update("UPDATE tb_user SET password=? WHERE id=1 AND username='admin'", hash));
        assertEquals(1, db.update("UPDATE tb_user SET password=?,nickname='值班操作员' WHERE id=? AND username='mps-observer'", hash, actor));
        assertEquals(1, db.update("INSERT INTO tb_user(id,username,password,nickname) VALUES (?,?,?,?)",
            actor + 1, "mps-reviewer", hash, "证据复核员"));
        assertEquals(1, db.update("INSERT INTO tb_user(id,username,password,nickname) VALUES (?,?,?,?)",
            actor + 2, "mps-outside", hash, "普通用户"));
        String release = templates.publish(1).releaseId();
        templates.assign(1, release, new Grant(actor, device, channel, true, false));
        templates.assign(1, release, new Grant(actor + 1, device, channel, false, true));
        return release;
    }
}
