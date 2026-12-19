package io.github.lunasaw.voglander.service.iptv;

import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvApiProperties;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Mode;
import io.github.lunasaw.voglander.manager.manager.iptv.IptvSyncLogManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Locale;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = {"iptv.api.enable", "voglander.task.runtime-enabled"}, havingValue = "true")
@ConditionalOnProperty(name = "voglander.task.enabled", havingValue = "true", matchIfMissing = true)
public class IptvSyncJob {
    private final IptvApiProperties config;
    private final IptvSyncService sync;
    private final IptvSyncLogManager logs;

    @Scheduled(zone = "Asia/Shanghai", cron = "${iptv.api.sync-cron:0 0 2 * * ?}")
    public void schedule() {
        LocalDateTime now = LocalDateTime.now(IptvSync.ZONE).withNano(0);
        var cron = CronExpression.parse(config.getSyncCron());
        // Nodes may wake at different times. Use the actual scheduled instant, never a node's arrival time.
        LocalDateTime slot = null;
        for (var candidate = cron.next(now.minusMinutes(10)); candidate != null && !candidate.isAfter(now);
             candidate = cron.next(candidate)) {
            slot = candidate;
        }
        if (slot == null) {
            log.warn("跳过已过期的 IPTV 调度");
            return;
        }
        var result = sync.scheduled(Mode.valueOf(config.getSyncMode().toUpperCase(Locale.ROOT)), slot);
        if (result.status() != IptvSyncService.Status.ACCEPTED) {
            log.warn("跳过 IPTV 调度 time={}, reason={}", slot, result.status());
        }
    }

    @Scheduled(fixedDelay = 30000)
    public void recover() {
        if (logs.recover() > 0) {
            log.warn("已关闭失去执行权的 IPTV 同步记录");
        }
    }
}
