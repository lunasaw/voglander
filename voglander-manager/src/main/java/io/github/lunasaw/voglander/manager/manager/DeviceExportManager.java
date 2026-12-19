package io.github.lunasaw.voglander.manager.manager;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import io.github.lunasaw.voglander.client.domain.task.TaskCompletionContext;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceExportRowDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskDTO;
import io.github.lunasaw.voglander.repository.entity.DeviceExportDO;
import io.github.lunasaw.voglander.repository.mapper.DeviceExportMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.Assert;

/** The only owner of private device CSV artifacts. Core task state belongs to the task engine. */
@Component
public class DeviceExportManager {
    private final DeviceExportMapper exports;
    private final Clock clock;

    @Autowired
    public DeviceExportManager(DeviceExportMapper exports) {
        this(exports, Clock.systemDefaultZone());
    }

    public DeviceExportManager(DeviceExportMapper exports, Clock clock) {
        this.exports = exports;
        this.clock = clock;
    }

    public Long upperBound() {
        return exports.upperBound();
    }

    public List<DeviceExportRowDTO> readBatch(Long after, long upper, int limit) {
        Assert.isTrue(limit > 0 && limit <= 500, "Invalid batch size");
        return exports.readBatch(after, upper, limit).stream()
            .map(row -> new DeviceExportRowDTO(row.getId(), row.getDeviceId(), row.getName(),
                row.getType(), row.getStatus())).toList();
    }

    public String stage(TaskCompletionContext context, String owner, int count, byte[] csv, long ttlMs) {
        Assert.isTrue(count >= 0 && count <= 100_000 && csv.length > 0 && csv.length <= 8 * 1024 * 1024,
            "Invalid device export size");
        var file = new DeviceExportDO();
        file.setResultId(UUID.randomUUID().toString().replace("-", ""));
        file.setTaskId(context.taskId());
        file.setExecutionId(context.executionId());
        file.setAttempt(context.attempt());
        file.setOwnerId(owner);
        file.setState("STAGED");
        file.setRowCount(count);
        file.setByteCount(csv.length);
        file.setSha256(digest(csv));
        file.setCreatedMs(clock.millis());
        file.setExpiresMs(Math.addExact(file.getCreatedMs(), ttlMs));
        file.setContent(csv);
        if (exports.insert(file) != 1) throw new ServiceException(ServiceExceptionEnum.TASK_HANDLER_FAILED);
        return file.getResultId();
    }

    /** Invoked only inside BizTaskCompletionManager's transaction. The same generation can be replayed. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void promote(TaskCompletionContext context, String owner, String id) {
        if (exports.promote(id, context.taskId(), context.executionId(), context.attempt(), owner,
            LocalDateTime.now(clock), clock.millis()) != 1
            && exports.countReady(id, context.taskId(), context.executionId(), context.attempt(), owner) != 1) {
            throw new ServiceException(ServiceExceptionEnum.TASK_STATE_CONFLICT);
        }
    }

    public void discard(TaskCompletionContext context, String owner, String id) {
        exports.discard(id, context.taskId(), context.executionId(), context.attempt(), owner);
    }

    public byte[] download(BizTaskDTO task) {
        DeviceExportDO file = exports.download(task.getResultRefId(), task.getTaskId(), task.getLastExecutionId(),
            task.getOwnerId(), clock.millis());
        if (file == null || file.getExpiresMs() <= clock.millis()) {
            throw new ServiceException(ServiceExceptionEnum.TASK_NOT_FOUND);
        }
        byte[] bytes = file.getContent();
        if (bytes == null || bytes.length != file.getByteCount() || !digest(bytes).equals(file.getSha256())) {
            throw new ServiceException(ServiceExceptionEnum.TASK_HANDLER_FAILED);
        }
        return bytes;
    }

    public int deleteExpired() {
        long now = clock.millis();
        List<String> ids = exports.expired(now, 100);
        return ids.isEmpty() ? 0 : exports.deleteExpired(now, ids);
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
