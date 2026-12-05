package io.github.lunasaw.voglander.web.api.onvif;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import java.net.URI;
import static org.junit.jupiter.api.Assertions.*;

class OnvifNetworkTest {
    @Test
    void disabledAndOnlyConfiguredCameraSubnetAllowed() {
        var disabled = new OnvifNetwork("");
        assertFalse(disabled.enabled());
        assertThrows(ResponseStatusException.class, () -> disabled.device("http://192.168.20.1/onvif/device_service"));
        var policy = new OnvifNetwork("192.168.20.0/24,127.0.0.1/32");
        for (String rejected : new String[] {
            "http://192.168.21.1/onvif", "http://169.254.169.254/", "http://camera.lan/",
            "http://127.1/", "http://2130706433/", "http://user:pass@192.168.20.1/",
            "file:///etc/passwd", "http://192.168.20.1:99999/"}) {
            assertThrows(ResponseStatusException.class, () -> policy.device(rejected), rejected);
        }
        assertEquals("192.168.20.10", policy.device("http://192.168.20.10/onvif/device_service").getHost());
    }

    @Test
    void onlySameCameraMaySupplyMediaAndRtspTargets() {
        var network = new OnvifNetwork("192.168.20.0/24");
        URI camera = network.device("https://192.168.20.10/onvif/device_service");
        assertThrows(ResponseStatusException.class, () -> network.media(camera, "http://192.168.20.10/media"));
        assertThrows(ResponseStatusException.class, () -> network.media(camera, "https://192.168.20.11/media"));
        assertThrows(ResponseStatusException.class, () -> network.rtsp(camera, "rtsp://192.168.20.11/main"));
        assertThrows(ResponseStatusException.class, () -> network.rtsp(camera, "rtsp://username:secret@192.168.20.10/main"));
        assertEquals(8554, network.rtsp(camera,"rtsp://192.168.20.10:8554/main").getPort());
    }
}
