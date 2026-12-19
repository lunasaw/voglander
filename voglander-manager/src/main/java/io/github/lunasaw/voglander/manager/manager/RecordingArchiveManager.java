package io.github.lunasaw.voglander.manager.manager;

import java.util.List;

import io.github.lunasaw.voglander.repository.entity.RecordingArchiveDO;
import io.github.lunasaw.voglander.repository.mapper.RecordingArchiveMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.Assert;

/** Transactions never encompass mount I/O. Playback pins and cleanup claims compete on the same row. */
@Component
@RequiredArgsConstructor
public class RecordingArchiveManager {
    private final RecordingArchiveMapper mapper;

    public record Segment(String key, String nodeId, long nodePk, String deviceId, String channelId, String app,
                          String stream, String day, String fileName, long startedAt, long closedAt, long bytes,
                          String fingerprint, long protectedUntil, String state) {}

    @Transactional(rollbackFor = Exception.class)
    public void publish(String scan, String node, String device, String channel, long from, long to,
                        List<Segment> segments, boolean complete) {
        mapper.markScan(scan, complete ? 1 : 0);
        if (complete) mapper.markMissing(node, device, channel, from, to);
        for (Segment segment : segments) {
            Assert.isTrue(segment.nodeId().equals(node) && segment.deviceId().equals(device)
                && segment.channelId().equals(channel), "Archive source changed");
            mapper.record(toRow(segment));
        }
    }

    public boolean covered(String scan) {
        return Integer.valueOf(1).equals(mapper.completed(scan));
    }

    public Segment find(String key) {
        return segment(mapper.find(key));
    }

    public List<Segment> search(List<String> nodes, String device, String channel, long from, long to,
                                Segment after, int limit) {
        Assert.isTrue(limit > 0 && limit <= 500 && !nodes.isEmpty(), "Invalid archive scope");
        return mapper.search(nodes, device, channel, from, to, after == null ? null : after.startedAt(),
            after == null ? null : after.nodeId(), after == null ? null : after.key(), limit)
            .stream().map(RecordingArchiveManager::segment).toList();
    }

    public List<Segment> page(String nodeId, String afterKey, int limit) {
        Assert.isTrue(limit > 0 && limit <= 500, "Invalid archive page size");
        return mapper.page(nodeId, afterKey, limit).stream().map(RecordingArchiveManager::segment).toList();
    }

    public boolean protect(String key, long until) {
        if (mapper.protect(key, until) == 1) return true;
        // Some drivers report changed rows rather than matched rows for a repeated grant.
        var row = find(key);
        return row != null && "ACTIVE".equals(row.state()) && row.protectedUntil() >= until;
    }

    public boolean hasReaders(String key) {
        return !Integer.valueOf(0).equals(mapper.readers(key));
    }

    public boolean beginRead(String key, long now) {
        return mapper.beginRead(key, now) == 1;
    }

    public void endRead(String key) {
        Assert.state(mapper.endRead(key) == 1, "Archive read pin missing");
    }

    public boolean claimDeletion(String key, long now) {
        return mapper.claimDeletion(key, now) == 1;
    }

    public boolean finishDeletion(String key, boolean deleted) {
        return mapper.finishDeletion(key, deleted ? "DELETED" : "ACTIVE") == 1;
    }

    private static Segment segment(RecordingArchiveDO row) {
        if (row == null) return null;
        return new Segment(row.getSegmentKey(), row.getNodeId(), row.getNodePk(), row.getDeviceId(), row.getChannelId(),
            row.getApp(), row.getStream(), row.getDayName(), row.getFileName(), row.getStartedAt(), row.getClosedAt(),
            row.getByteCount(), row.getFingerprint(), row.getProtectedUntil(), row.getState());
    }

    private static RecordingArchiveDO toRow(Segment segment) {
        var row = new RecordingArchiveDO();
        row.setSegmentKey(segment.key());
        row.setNodeId(segment.nodeId());
        row.setNodePk(segment.nodePk());
        row.setDeviceId(segment.deviceId());
        row.setChannelId(segment.channelId());
        row.setApp(segment.app());
        row.setStream(segment.stream());
        row.setDayName(segment.day());
        row.setFileName(segment.fileName());
        row.setStartedAt(segment.startedAt());
        row.setClosedAt(segment.closedAt());
        row.setByteCount(segment.bytes());
        row.setFingerprint(segment.fingerprint());
        return row;
    }
}
