package io.github.lunasaw.voglander.repository.device;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Predicate;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Fixed joins and driver-specific time reads shared by the map and historical position queries. */
@Repository
public class DevicePositionQueryStore {
    private final JdbcTemplate jdbc;

    public DevicePositionQueryStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Metadata(String deviceId, String deviceExtend, String positionExtend) {}
    public record Point(String longitude, String latitude) {}
    public record Row(Metadata metadata, String name, int type, int status, Point point,
                      String reportedAt, String receivedAt, boolean canonical) {}

    public List<Row> overview(Predicate<Metadata> canonical) {
        return jdbc.query("""
            SELECT d.device_id, d.name, d.type, d.status, d.extend AS device_extend,
                   p.longitude, p.latitude, p.position_time, p.create_time, p.extend AS position_extend
            FROM tb_device d
            LEFT JOIN tb_device_position p ON p.id = (
                SELECT p2.id FROM tb_device_position p2 WHERE p2.device_id = d.device_id
                ORDER BY p2.position_time DESC, p2.id DESC LIMIT 1)
            WHERE (d.type IN (1, 2) AND LENGTH(d.device_id) = 20)
               OR (d.type = 3 AND SUBSTRING(d.device_id, 1, 6) = 'onvif-' AND EXISTS (
                    SELECT 1 FROM tb_onvif_device o WHERE o.id = SUBSTRING(d.device_id, 7)
               ))
            ORDER BY d.device_id LIMIT 500
            """, (rs, n) -> read(rs, canonical));
    }

    public Row receivedBy(String device, LocalDateTime receivedBy, Predicate<Metadata> canonical) {
        var rows = jdbc.query("""
            SELECT d.device_id, d.name, d.type, d.status, d.extend AS device_extend,
                   p.longitude, p.latitude, p.position_time, p.create_time, p.extend AS position_extend
            FROM tb_device_position p JOIN tb_device d ON d.device_id = p.device_id
            WHERE p.device_id = ? AND p.create_time <= ?
            ORDER BY p.position_time DESC, p.id DESC LIMIT 1
            """, setter -> {
            setter.setString(1, device);
            setter.setObject(2, receivedBy);
        }, (rs, n) -> read(rs, canonical));
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Point reportedAndReceivedBy(String device, LocalDateTime limit) {
        var rows = jdbc.query("""
            SELECT longitude,latitude FROM tb_device_position
            WHERE device_id=? AND create_time<=? AND position_time<=?
            ORDER BY position_time DESC,id DESC LIMIT 1
            """, bind -> {
            bind.setString(1, device);
            bind.setObject(2, limit);
            bind.setObject(3, limit);
        }, (rs, n) -> new Point(rs.getString(1), rs.getString(2)));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static Row read(ResultSet rs, Predicate<Metadata> canonical) throws SQLException {
        var metadata = new Metadata(rs.getString("device_id"), rs.getString("device_extend"), rs.getString("position_extend"));
        boolean convert = canonical.test(metadata);
        return new Row(metadata, rs.getString("name"), rs.getInt("type"), rs.getInt("status"),
            new Point(rs.getString("longitude"), rs.getString("latitude")),
            time(rs, "position_time", convert), time(rs, "create_time", convert), convert);
    }

    // Only seeded locations use getTimestamp. Ordinary rows retain the JDBC driver's original text.
    private static String time(ResultSet rs, String column, boolean canonical) throws SQLException {
        if (!canonical) return rs.getString(column);
        var timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant().toString();
    }
}
