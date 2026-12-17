package io.github.lunasaw.voglander.web.api.vision.plugin.events;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import javax.sql.DataSource;

import com.alibaba.fastjson2.JSONException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventReader;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

class VisionEventFrameTest {
    private final ObjectMapper legacy = new ObjectMapper();

    @Test
    void preservesLegacyDataBytesAndEscapedLiterals() throws Exception {
        for (int i = 0; i <= 0x9f; i++) {
            var text = "相机🎦" + (char) i + "\\u001a" + '\\' + (char) i + "\\\\" + (char) i;
            compare(new VisionPluginEventReader.Summary(Long.toString(Long.MAX_VALUE), text, text, text, Long.MIN_VALUE));
        }
        compare(new VisionPluginEventReader.Summary("0", null, null, null, Long.MAX_VALUE));
        compare(new VisionPluginEventReader.Summary("1", "<&>", "a/b", "\u2028\u2029", 0));
    }

    private void compare(VisionPluginEventReader.Summary event) throws Exception {
        assertArrayEquals(legacy.writeValueAsString(event).getBytes(UTF_8), VisionEventFrame.encode(event).getBytes(UTF_8));
    }

    @SuppressWarnings("unchecked")
    @Test
    void encodingFailureRejectsTheWholeWindow() throws Exception {
        var authentication = mock(AuthenticatedUserResolver.class);
        var actor = new UserDTO();
        when(authentication.resolveBearer("actor")).thenReturn(actor);
        ObjectProvider<VisionPluginTaskEventAccess> access = mock(ObjectProvider.class);
        when(access.getIfUnique()).thenReturn((user, task) ->
            Optional.of(new VisionPluginTaskEventAccess.AuthorizedTask("site", task)));
        var controller = new VisionPluginEventReadController(mock(DataSource.class), authentication, access);
        var reader = mock(VisionPluginEventReader.class);
        var event = new VisionPluginEventReader.Summary("1", "id", "exec", "person", 1);
        when(reader.read("site", "task", 0, 50)).thenReturn(new VisionPluginEventReader.Window(List.of(event), "1", false));
        ReflectionTestUtils.setField(controller, "reader", reader);
        try (var encoder = mockStatic(VisionEventFrame.class)) {
            encoder.when(() -> VisionEventFrame.encode(event)).thenThrow(new JSONException("encoding failed"));
            var failure = assertThrows(ResponseStatusException.class, () -> controller.stream("task", "actor", null, 50));
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, failure.getStatusCode());
            encoder.verify(() -> VisionEventFrame.encode(event));
        }
    }
}
