package io.github.lunasaw.voglander.repository.monitoring;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** The two monitoring samplers use different event timestamps and data source bindings. */
@Repository
public class MonitoringEventStore {
    private static final DateTimeFormatter SEARCH_TIME = DateTimeFormatter
        .ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSSSS'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter RECEIVED_TIME = DateTimeFormatter
        .ofPattern("uuuu-MM-dd'T'HH:mm:ss.nnnnnnnnn'Z'").withZone(ZoneOffset.UTC);

    private final JdbcTemplate search;
    private final ObjectProvider<JdbcTemplate> received;

    public MonitoringEventStore(DataSource dataSource, ObjectProvider<JdbcTemplate> received) {
        this.search = new JdbcTemplate(dataSource);
        this.received = received;
    }

    public long countBySearchTime(long from, long to) {
        String fromUtc30 = SEARCH_TIME.format(Instant.ofEpochMilli(from));
        String toUtc30 = SEARCH_TIME.format(Instant.ofEpochMilli(to));
        Long count = search.queryForObject("SELECT COUNT(*) FROM tb_event WHERE search_at >= ? AND search_at < ?",
            Long.class, fromUtc30, toUtc30);
        return count == null ? 0 : count;
    }

    public long countReceivedInLast(long windowMillis) {
        JdbcTemplate jdbc = received.getIfAvailable();
        if (jdbc == null) throw new IllegalStateException("事件数据源未配置");
        long cutoff = System.currentTimeMillis() - windowMillis;
        String cutoffUtc30 = RECEIVED_TIME.format(Instant.ofEpochMilli(cutoff));
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM tb_event WHERE received_at >= ?", Long.class, cutoffUtc30);
        return count == null ? 0 : count;
    }
}
