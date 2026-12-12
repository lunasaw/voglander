package io.github.lunasaw.voglander.web.api.device.map;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import static org.junit.jupiter.api.Assertions.*;
import static io.github.lunasaw.voglander.web.api.device.map.AmapBusinessSettingsTest.*;

class AmapSettingsRedactionTest {
    @Test void diagnosticsAreBoundedAndRedacted(@TempDir Path dir) throws Exception {
        var log = (Logger) LoggerFactory.getLogger(AmapBusinessSettings.class);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        log.addAppender(events);
        try {
            var old = settings(dir, "A");
            old.save(WEB, CODE);
            var next = settings(dir, "B");
            assertAll(
                () -> assertFalse(old.current().toString().contains(CODE)),
                () -> assertFalse(new AmapBusinessSettingsController.Update(WEB, CODE).toString().contains(CODE)),
                () -> { next.current(); next.current(); },
                () -> assertEquals(1, events.list.size()));
            var event = events.list.get(0);
            assertNull(event.getThrowableProxy());
            assertEquals("AMAP_SECURITY_CODE_UNREADABLE", event.getFormattedMessage());
        } finally {
            log.detachAppender(events);
            events.stop();
        }
    }
}
