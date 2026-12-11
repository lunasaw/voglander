package io.github.lunasaw.voglander.service.vision.plugin.events;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/** Site and task come from the trusted reader authorization path. Returns metadata only, never raw results or evidence. */
public final class VisionPluginEventReader {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    public static final int MAX_LIMIT = 100;

    private final DataSource dataSource;

    public VisionPluginEventReader(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource);
    }

    /** Cursor is a string on the wire, so a browser never truncates a BIGINT. */
    public record Summary(String cursor, String eventId, String executionId, String detectionType, long acceptedAtMs) {}

    public record Window(List<Summary> events, String nextCursor, boolean hasMore) {}

    public Window read(String trustedSite, String trustedTask, long after, int limit) throws SQLException {
        if (!validId(trustedSite) || !validId(trustedTask) || after < 0 || limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("Invalid vision event window");
        }
        try (var conn = dataSource.getConnection(); var p = conn.prepareStatement("""
            SELECT o.event_cursor, e.event_id, e.execution_id, e.detector, e.accepted_at_ms
            FROM tb_vision_plugin_event_outbox o JOIN tb_vision_plugin_event e ON e.event_cursor = o.event_cursor
            WHERE o.site_key = ? AND e.site_key = ? AND e.task_id = ? AND o.event_cursor > ?
            ORDER BY o.event_cursor LIMIT ?
            """)) {
            p.setQueryTimeout(4);
            p.setString(1, trustedSite);
            p.setString(2, trustedSite);
            p.setString(3, trustedTask);
            p.setLong(4, after);
            p.setInt(5, limit + 1);
            try (var r = p.executeQuery()) {
                var items = new ArrayList<Summary>(limit);
                while (items.size() < limit && r.next()) {
                    items.add(new Summary(Long.toString(r.getLong(1)), r.getString(2), r.getString(3), r.getString(4), r.getLong(5)));
                }
                var next = items.isEmpty() ? Long.toString(after) : items.get(items.size() - 1).cursor();
                return new Window(List.copyOf(items), next, items.size() == limit && r.next());
            }
        }
    }

    public static boolean validId(String value) { return value != null && ID.matcher(value).matches(); }
}
