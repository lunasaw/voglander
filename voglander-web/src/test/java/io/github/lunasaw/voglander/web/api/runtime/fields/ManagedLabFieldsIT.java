package io.github.lunasaw.voglander.web.api.runtime.fields;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = {
    "voglander.protocol-lab.enabled=true", "voglander.protocol-lab.managed-local=true",
    "voglander.protocol-lab.push.auto=false", "voglander.protocol-lab.push.zlm-mode=true"
})
class ManagedLabFieldsIT extends FieldHttp {
    @Test
    void managedLab() throws Exception {
        var config = get("/api/v1/lab/client/config");
        var expected = response(17900912).getJSONObject("data");
        same(expected, config, "managedLocal", "clientId", "serverId", "serverPort");
        assertEquals("127.0.0.1", config.get("serverIp"));
        assertEquals(expected.get("serverId"), config.get("serverDomain"));
        assertEquals(false, config.get("targetCustomized"));
        assertEquals(false, config.get("pushAuto"));
        assertEquals(true, config.get("pushZlmMode"));
        assertFalse(config.containsKey("ffmpegPath"));
        assertFalse(config.containsKey("mediaFile"));
    }
}
