package io.github.lunasaw.voglander.manager.manager.iptv;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Listing;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Claim;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Detail;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Log;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Mode;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Trigger;
import io.github.lunasaw.voglander.repository.domain.iptv.IptvExecution;
import io.github.lunasaw.voglander.repository.entity.IptvSyncLogDO;
import io.github.lunasaw.voglander.repository.mapper.IptvSyncLogMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.Assert;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

@Component
@RequiredArgsConstructor
public class IptvSyncLogManager {
    private final IptvSyncLogMapper logs;

    public boolean hasActive() {
        return logs.exists(new LambdaQueryWrapper<IptvSyncLogDO>().eq(IptvSyncLogDO::getActiveSlot, 1));
    }

    public boolean owns(Claim claim) {
        return logs.owns(execution(claim), LocalDateTime.now()) == 1;
    }

    public boolean scheduled(LocalDateTime slot) {
        Assert.notNull(slot, "调度时间不能为空");
        return logs.exists(new LambdaQueryWrapper<IptvSyncLogDO>().eq(IptvSyncLogDO::getScheduledFor, slot));
    }

    /** The task, first execution and unique reservation must be accepted by the same transaction. */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public long reserve(String taskId, String executionId, Mode mode, Trigger trigger, LocalDateTime slot) {
        Assert.hasText(taskId, "任务标识不能为空");
        Assert.hasText(executionId, "执行标识不能为空");
        Assert.notNull(mode, "同步模式不能为空");
        Assert.notNull(trigger, "触发方式不能为空");
        Assert.isTrue((trigger == Trigger.SCHEDULED) == (slot != null), "调度时间与触发方式不符");
        var row = new IptvSyncLogDO();
        row.setTaskId(taskId);
        row.setExecutionId(executionId);
        row.setSyncType(mode.name());
        row.setTriggerType(trigger.name());
        row.setStatus("RUNNING");
        row.setActiveSlot(1);
        row.setStartTime(LocalDateTime.now(IptvSync.ZONE));
        row.setScheduledFor(slot);
        Assert.state(logs.insert(row) == 1 && row.getId() != null, "无法创建同步记录");
        return row.getId();
    }

    @Transactional(rollbackFor = Exception.class)
    public int recover() {
        return logs.recover(LocalDateTime.now(), LocalDateTime.now(IptvSync.ZONE));
    }

    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void enter(Claim claim) {
        var execution = execution(claim);
        // Take SQLite's writer lock before the read. Other dialects also lock both kernel rows.
        Assert.state(logs.enter(execution, LocalDateTime.now()) == 1, "同步执行已失效");
        Assert.state(claim.executionId().equals(logs.lockExecution(execution, LocalDateTime.now())), "同步执行已失效");
    }

    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void progress(Claim claim, List<Detail> details, boolean changed) {
        // enter() takes a write lock with a provisional increment. Publish it only for a changed group.
        Assert.state(logs.saveProgress(execution(claim), LocalDateTime.now(), summary(details), changed) == 1,
            "同步执行已失效");
    }

    private IptvSyncLogDO summary(List<Detail> details) {
        var row = new IptvSyncLogDO();
        row.setAddedCount(details.stream().mapToInt(Detail::getAddedCount).sum());
        row.setUpdatedCount(details.stream().mapToInt(Detail::getUpdatedCount).sum());
        row.setSkippedCount(details.stream().mapToInt(Detail::getSkippedCount).sum());
        row.setSyncDetails(JSON.toJSONString(details));
        return row;
    }

    @Transactional(rollbackFor = Exception.class)
    public void fail(Claim claim, List<Detail> details) {
        Assert.state(logs.finish(execution(claim), LocalDateTime.now(), LocalDateTime.now(IptvSync.ZONE), "FAILED",
            "同步未全部完成", summary(details)) == 1, "同步执行已失效");
    }

    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void complete(Claim claim) {
        if (logs.finish(execution(claim), LocalDateTime.now(), LocalDateTime.now(IptvSync.ZONE), "SUCCESS", null, null) != 1) {
            boolean completed = logs.exists(new LambdaQueryWrapper<IptvSyncLogDO>()
                .eq(IptvSyncLogDO::getTaskId, claim.taskId()).eq(IptvSyncLogDO::getExecutionId, claim.executionId())
                .eq(IptvSyncLogDO::getSyncType, claim.mode().name()).eq(IptvSyncLogDO::getStatus, "SUCCESS"));
            Assert.state(completed, "同步执行已失效");
        }
    }

    private IptvExecution execution(Claim claim) {
        Assert.state(claim.attempt() == 1, "同步执行已失效");
        return new IptvExecution(claim.taskId(), claim.executionId(), claim.attempt(), claim.mode().name());
    }

    public Listing<Log> page(String status, int page, int size) {
        long offset = Listing.offset(page, size);
        Assert.isTrue(status == null || Set.of("RUNNING", "SUCCESS", "FAILED").contains(status), "参数错误");
        long count = logs.selectCount(new LambdaQueryWrapper<IptvSyncLogDO>().eq(status != null,
            IptvSyncLogDO::getStatus, status));
        List<Log> items = offset >= count ? List.of() : logs.selectPageByStatus(status, offset, size).stream()
            .map(row -> new Log(row.getId(), row.getSyncType(), row.getTriggerType(), row.getStatus(), row.getStartTime(),
                row.getEndTime(), row.getAddedCount(), row.getUpdatedCount(), row.getSkippedCount(), row.getErrorMessage(),
                row.getSyncDetails() == null ? List.of() : JSON.parseArray(row.getSyncDetails(), Detail.class)))
            .toList();
        return new Listing<>(count, items);
    }
}
