package io.github.lunasaw.voglander.service.vision.plugin.events;

import io.github.lunasaw.voglander.manager.manager.vision.VisionPluginEventManager;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/** Site and task come from the trusted reader authorization path. Returns metadata only, never raw results or evidence. */
public final class VisionPluginEventReader {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    public static final int MAX_LIMIT = 100;

    private final VisionPluginEventManager events;

    public VisionPluginEventReader(DataSource dataSource) {
        this.events = new VisionPluginEventManager(Objects.requireNonNull(dataSource));
    }

    /** Cursor is a string on the wire, so a browser never truncates a BIGINT. */
    public record Summary(String cursor, String eventId, String executionId, String detectionType, long acceptedAtMs) {}

    public record Window(List<Summary> events, String nextCursor, boolean hasMore) {}

    public Window read(String trustedSite, String trustedTask, long after, int limit) throws SQLException {
        if (!validId(trustedSite) || !validId(trustedTask) || after < 0 || limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("Invalid vision event window");
        }
        var page = events.window(trustedSite, trustedTask, after, limit);
        var items = page.items().stream()
            .map(r -> new Summary(r.cursor(), r.eventId(), r.execution(), r.detector(), r.at())).toList();
        return new Window(items, page.next(), page.more());
    }

    public static boolean validId(String value) { return value != null && ID.matcher(value).matches(); }
}
