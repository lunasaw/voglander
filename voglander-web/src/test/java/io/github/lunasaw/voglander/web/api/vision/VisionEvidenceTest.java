package io.github.lunasaw.voglander.web.api.vision;

import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.intergration.wrapper.image.storage.LocalImageStorageService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class VisionEvidenceTest {
    static final String ID = "1".repeat(32) + ".jpg";
    static final String TOKEN = "2".repeat(48);
    @TempDir Path files;

    @Test
    void loopbackTokenAndKeyAreRequiredAndBytesSurviveStorage() throws Exception {
        var config = new ImageProperties();
        var storage = new LocalImageStorageService(files, "local");
        var api = new VisionEvidence(storage, config, TOKEN);
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("127.0.0.1");
        request.setContent("example".getBytes(StandardCharsets.UTF_8));
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
            () -> api.put(ID, request)).getStatusCode());
        request.addHeader("X-Vision-Token", TOKEN);
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
            () -> api.put("../other.jpg", request)).getStatusCode());
        request.setRemoteAddr("10.0.0.1");
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
            () -> api.put(ID, request)).getStatusCode());
        request.setRemoteAddr("127.0.0.1");
        assertEquals(HttpStatus.NO_CONTENT, api.put(ID, request).getStatusCode());
        assertArrayEquals("example".getBytes(StandardCharsets.UTF_8), api.fetch(ID).getBody());
        assertEquals(HttpStatus.NO_CONTENT, api.delete(ID, request).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, api.fetch(ID).getStatusCode());
    }
}
