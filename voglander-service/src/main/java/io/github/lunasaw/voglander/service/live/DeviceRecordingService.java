package io.github.lunasaw.voglander.service.live;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.Semaphore;

import org.springframework.stereotype.Service;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.gb28181.common.entity.response.DeviceRecord;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ChannelArchiveCommand;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.RecordInfoCacheManager;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class DeviceRecordingService {
    private final DeviceChannelManager channels;
    private final ChannelArchiveCommand command;
    private final RecordInfoCacheManager replies;
    private final Semaphore concurrentQueries = new Semaphore(16);

    public record Recording(String deviceId, String name, String startTime, String endTime) {}

    public List<Recording> query(String device, String channel, String start, String end) {
        RecordRange range = RecordRange.parse(start, end);
        if (channels.getDtoByDeviceId(device, channel) == null) {
            throw new IllegalArgumentException("设备通道不存在");
        }
        if (!concurrentQueries.tryAcquire()) {
            throw new ServiceException(ServiceExceptionEnum.STREAM_NOT_READY.getCode(), "录像查询繁忙，请稍后再试");
        }
        try {
            String sn = command.query(device, channel, start, end);
            long deadline = System.nanoTime() + Duration.ofSeconds(12).toNanos();
            while (System.nanoTime() < deadline) {
                String json = replies.get(device, sn);
                if (json != null) {
                    DeviceRecord report = JSON.parseObject(json, DeviceRecord.class);
                    List<DeviceRecord.RecordItem> records = report.getRecordList();
                    if (report.getSumNum() == 0) return List.of();
                    if (records != null && records.size() >= report.getSumNum()) {
                        return select(records, device, channel, range);
                    }
                }
                Thread.sleep(200);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            concurrentQueries.release();
        }
        throw new ServiceException(ServiceExceptionEnum.STREAM_NOT_READY.getCode(), "设备未在 12 秒内返回完整录像目录");
    }

    static List<Recording> select(List<DeviceRecord.RecordItem> records, String device, String channel, RecordRange range) {
        var result = new LinkedHashMap<String, Recording>();
        for (var item : records) {
            if (!channel.equals(item.getDeviceId()) && !device.equals(item.getDeviceId())) continue;
            try {
                var first = LocalDateTime.parse(item.getStartTime());
                var last = LocalDateTime.parse(item.getEndTime());
                if (last.isAfter(first) && last.isAfter(range.start()) && first.isBefore(range.end())) {
                    var from = first.isBefore(range.start()) ? range.start() : first;
                    var to = last.isAfter(range.end()) ? range.end() : last;
                    String start = from.format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME);
                    String end = to.format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME);
                    result.putIfAbsent(start + '/' + end, new Recording(channel, item.getName(), start, end));
                }
            } catch (RuntimeException ignored) {
                // One malformed device item should not hide the other recordings.
            }
        }
        return result.values().stream().sorted(java.util.Comparator.comparing(Recording::startTime)).toList();
    }
}
