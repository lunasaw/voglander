package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import io.github.lunasaw.voglander.common.constant.device.StartupExampleIdentity;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import io.github.lunasaw.gbproxy.client.transmit.cmd.ClientCommandSender;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.voglander.common.constant.cascade.CascadeConstant;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadePlatformDTO;
import io.github.lunasaw.voglander.manager.manager.CascadePlatformManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 级联上级平台注册与心跳调度器。
 *
 * <p>每个 enabled 平台拥有两套独立的 {@link ScheduledFuture}（C1）：
 * <ul>
 *   <li><b>注册续期</b>：按 {@code registerExpires} 的 2/3 周期重发 REGISTER，保持注册有效；</li>
 *   <li><b>保活心跳</b>：独立的 Keepalive MESSAGE 心跳（默认 60s），仅在 ONLINE 时发送。</li>
 * </ul>
 * 注册续期与保活心跳是 GB28181 §9.1 的两个独立机制。单个平台失败不影响其他平台。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CascadeClientScheduler {

    private final CascadePlatformManager cascadePlatformManager;
    private final CascadeDeviceSupplier  cascadeDeviceSupplier;
    private final CascadeKeepaliveSender keepaliveSender;
    private final Map<String, Heartbeat> heartbeats = new ConcurrentHashMap<>();
    static final int MISSED_HEARTBEATS = 3;

    /** 同一主键也可重启。每次启动持有独立的任务、心跳和注册代次。 */
    @RequiredArgsConstructor
    private static final class Heartbeat {
        private final Long rowId;
        private PeriodicTask registerTask;
        private PeriodicTask keepaliveTask;
        private java.util.concurrent.CompletableFuture<Boolean> pending;
        private int misses;
        private long registerAttempt;
        private volatile String localClientId;
        private String registerCallId;
        private LocalDateTime registeredConfigTime;
        private boolean authenticationRejected;
        private volatile CompletableFuture<Boolean> registration = CompletableFuture.completedFuture(false);
    }

    /** 每次换周期都创建新对象。即使改回相同周期，已排队的旧回调也不能重新生效。 */
    @RequiredArgsConstructor
    private static final class PeriodicTask {
        private final long period;
        private ScheduledFuture<?> future;
    }

    /** REGISTER 发出后等待成功/失败事件的最长时间，超时仍为 REGISTERING 则转 FAILED。 */
    @Value("${gateway.cascade.register-timeout-sec:" + CascadeConstant.DEFAULT_REGISTER_TIMEOUT_SEC + "}")
    private long                         registerTimeoutSeconds = CascadeConstant.DEFAULT_REGISTER_TIMEOUT_SEC;

    private final ScheduledExecutorService executor =
        Executors.newScheduledThreadPool(4, r -> {
            Thread t = new Thread(r, "cascade-register");
            t.setDaemon(true);
            return t;
        });

    /* ------------------------------------------------------------------ */
    /* 生命周期                                                             */
    /* ------------------------------------------------------------------ */

    /**
     * 启动调度。改用 {@link ApplicationReadyEvent} 而非 {@code @PostConstruct}：
     * 注册任务以 initialDelay=0 立即触发，必须确保此刻
     * <ul>
     *   <li>框架 {@code ClientCommandSender.INSTANCE} 已由 ApplicationContextAware 注入（否则 REGISTER 抛 "尚未初始化"）；</li>
     *   <li>{@code ServerStart}(CommandLineRunner) 已绑定 SIP 监听点；</li>
     *   <li>建表已完成。</li>
     * </ul>
     * 这些都在容器 ready 后才全部就绪，@PostConstruct 阶段均无保证。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        refreshRegistrations();
    }

    @PreDestroy
    public synchronized void destroy() {
        executor.shutdownNow();
        heartbeats.clear();
    }

    /* ------------------------------------------------------------------ */
    /* 公开 API                                                             */
    /* ------------------------------------------------------------------ */

    /**
     * 批量刷新：按平台编号、记录主键和生效周期核对任务。查询、替换和显式启停串行，周期任务只锁各自的心跳。
     * 由外部也可直接调用（测试 / 管理端手动触发）。
     */
    public synchronized void refreshRegistrations() {
        CascadePlatformDTO query = new CascadePlatformDTO();
        query.setEnabled(1);
        List<CascadePlatformDTO> platforms;
        try {
            platforms = loadEnabledPlatforms(query);
        } catch (Exception e) {
            // 空库 + @PostConstruct 竞态：tb_cascade_platform 可能尚未建出（与 SqliteSchemaInitializer
            // 无依赖顺序保证）。缺表/查询失败时跳过本次刷新并告警，不把次生 DB 异常上抛成启动阻断。
            log.warn("级联平台加载失败（疑似建表未就绪或空库），跳过本次刷新：{}", e.getMessage());
            return;
        }

        // 列表可能只有一页。缺席的平台先逐个按已保存的主键复查，读取全部成功后再变更任务。
        var missing = new HashSet<>(heartbeats.keySet());
        platforms.forEach(p -> missing.remove(p.getPlatformId()));
        Map<String, CascadePlatformDTO> checked = new HashMap<>();
        try {
            for (String key : missing) {
                checked.put(key, cascadePlatformManager.getById(heartbeats.get(key).rowId));
            }
        } catch (RuntimeException e) {
            log.warn("级联平台复查失败，保留当前调度: type={}", e.getClass().getSimpleName());
            return;
        }
        checked.forEach((key, row) -> {
            if (row != null && key.equals(row.getPlatformId()) && Objects.equals(row.getEnabled(), 1)) return;
            retire(key);
            if (row != null && !Objects.equals(row.getEnabled(), 1)) {
                cascadePlatformManager.updateRegisterStatus(row.getId(), CascadeConstant.RegisterStatus.OFFLINE);
            }
        });

        for (CascadePlatformDTO p : platforms) {
            if (StartupExampleIdentity.upstreamPlatform(p.getPlatformId())) continue;
            var existing = heartbeats.get(p.getPlatformId());
            if (existing == null || !Objects.equals(existing.rowId, p.getId())) {
                schedulePlatform(p);
            } else {
                // 同一行只换周期有变化的任务，保留在线状态、在途注册及心跳应答。
                synchronized (existing) {
                    scheduleRegister(p, existing);
                    scheduleKeepalive(p, existing);
                }
            }
        }
    }

    /** 启用调用方可能持有写入前的快照，迟到的启动请求也不能抢占同编号的新记录。 */
    public synchronized void startPlatform(CascadePlatformDTO platform) {
        var current = cascadePlatformManager.getById(platform.getId());
        if (current == null || !Objects.equals(current.getEnabled(), 1)
            || StartupExampleIdentity.upstreamPlatform(current.getPlatformId())) return;
        schedulePlatform(current);
    }

    /** 删除后无法再按主键查回平台编号，仍需撤销原记录的两项任务。 */
    public synchronized void stopPlatform(Long id) {
        if (id == null) return;
        heartbeats.forEach((key, heartbeat) -> {
            if (id.equals(heartbeat.rowId)) retire(key);
        });
        if (cascadePlatformManager.getById(id) != null) {
            cascadePlatformManager.updateRegisterStatus(id, CascadeConstant.RegisterStatus.OFFLINE);
        }
    }

    private void retire(String key) {
        var heartbeat = heartbeats.get(key);
        if (heartbeat == null) return;
        // 与在途回调互斥。移除后，迟到的注册、保活和超时回调均无法通过任务身份检查。
        synchronized (heartbeat) {
            heartbeats.remove(key);
            heartbeat.registration.complete(false);
            cancel(heartbeat.registerTask);
            cancel(heartbeat.keepaliveTask);
        }
        log.info("级联调度已停止: platformId={}", key);
    }

    private void schedulePlatform(CascadePlatformDTO platform) {
        String key = platform.getPlatformId();
        var previous = heartbeats.get(key);
        boolean restarting = previous != null && Objects.equals(previous.rowId, platform.getId());
        retire(key);
        // 同一行重启时，旧任务可能刚写入 REGISTERING。旧超时已失效，不能阻塞新的首次注册。
        if (restarting || Objects.equals(platform.getRegisterStatus(), CascadeConstant.RegisterStatus.REGISTERING)) {
            cascadePlatformManager.updateRegisterStatus(platform.getId(), CascadeConstant.RegisterStatus.OFFLINE);
        }
        var heartbeat = new Heartbeat(platform.getId());
        synchronized (heartbeat) {
            heartbeats.put(key, heartbeat);
            try {
                scheduleRegister(platform, heartbeat);
                scheduleKeepalive(platform, heartbeat);
            } catch (RuntimeException e) {
                retire(key);
                throw e;
            }
        }
        log.info("级联调度已启动: platformId={}", key);
    }

    /* ------------------------------------------------------------------ */
    /* 内部实现                                                             */
    /* ------------------------------------------------------------------ */

    /** 注册续期：按 registerExpires 的 2/3 周期重发 REGISTER（最短 60s），提前续期避免边界过期。 */
    private void scheduleRegister(CascadePlatformDTO platform, Heartbeat heartbeat) {
        long expires = platform.getRegisterExpires() != null ? platform.getRegisterExpires() : 3600L;
        long period = Math.max(60L, expires * 2 / 3);
        if (heartbeat.registerTask != null && heartbeat.registerTask.period == period) return;
        var task = new PeriodicTask(period);
        task.future = executor.scheduleWithFixedDelay(
            () -> synchronizedRegister(platform, heartbeat, task), 0, period, TimeUnit.SECONDS);
        cancel(heartbeat.registerTask);
        heartbeat.registerTask = task;
    }

    /** 保活心跳：独立的 Keepalive MESSAGE 周期任务（默认 60s）。 */
    private void scheduleKeepalive(CascadePlatformDTO platform, Heartbeat heartbeat) {
        long interval = platform.getKeepaliveInterval() != null
            ? Math.max(1, platform.getKeepaliveInterval()) : CascadeConstant.DEFAULT_KEEPALIVE_INTERVAL;
        if (heartbeat.keepaliveTask != null && heartbeat.keepaliveTask.period == interval) return;
        var task = new PeriodicTask(interval);
        task.future = executor.scheduleWithFixedDelay(
            () -> doKeepalive(platform, heartbeat, task), interval, interval, TimeUnit.SECONDS);
        cancel(heartbeat.keepaliveTask);
        heartbeat.keepaliveTask = task;
    }

    private void synchronizedRegister(CascadePlatformDTO platform, Heartbeat heartbeat, PeriodicTask task) {
        synchronized (heartbeat) {
            if (heartbeats.get(platform.getPlatformId()) != heartbeat || heartbeat.registerTask != task) return;
            try {
                var current = cascadePlatformManager.getById(platform.getId());
                if (current != null && Objects.equals(current.getEnabled(), 1)
                    && !Objects.equals(current.getRegisterStatus(), CascadeConstant.RegisterStatus.REGISTERING)) {
                    doRegister(current, heartbeat);
                }
            } catch (RuntimeException e) {
                log.warn("级联注册调度查询失败: platformId={}, type={}", platform.getPlatformId(), e.getClass().getSimpleName());
            }
        }
    }

    private void doRegister(CascadePlatformDTO platform, Heartbeat heartbeat) {
        // 同一份配置已被上级明确拒绝，保活和续期均不再重试。编辑配置或重新启用后恢复。
        if (heartbeat.authenticationRejected && Objects.equals(heartbeat.registeredConfigTime, platform.getUpdateTime())) return;
        heartbeat.authenticationRejected = false;
        heartbeat.registeredConfigTime = platform.getUpdateTime();
        heartbeat.registration.complete(false);
        heartbeat.registration = new CompletableFuture<>();
        long attempt = ++heartbeat.registerAttempt;
        heartbeat.registerCallId = null;
        heartbeat.localClientId = platform.getLocalClientId();
        try {
            FromDevice from = cascadeDeviceSupplier.buildFromDevice(platform);
            ToDevice   to   = cascadeDeviceSupplier.buildToDevice(platform);
            log.info("发起级联注册: {} -> {}", platform.getLocalClientId(), platform.getPlatformId());
            cascadePlatformManager.updateRegisterStatus(platform.getId(), CascadeConstant.RegisterStatus.REGISTERING);
            String callId = ClientCommandSender.sendRegisterCommand(from, to, platform.getRegisterExpires());
            heartbeat.registerCallId = callId;
            log.info("级联 REGISTER 已发送: platformId={}, localClientId={}, callId={}",
                platform.getPlatformId(), platform.getLocalClientId(), callId);
            scheduleRegisterTimeoutCheck(platform, heartbeat, attempt, callId);
        } catch (Exception e) {
            heartbeat.registerCallId = null;
            heartbeat.registration.complete(false);
            log.error("级联注册失败: platformId={}", platform.getPlatformId(), e);
            cascadePlatformManager.updateRegisterStatus(platform.getId(), CascadeConstant.RegisterStatus.FAILED);
        }
    }

    /** 只等待正在进行的同一次注册。上级可能在 200 OK 入库前紧接着下发首批查询。 */
    boolean awaitRegistration(CascadePlatformDTO platform) {
        var heartbeat = heartbeats.get(platform.getPlatformId());
        if (heartbeat == null || !Objects.equals(heartbeat.rowId, platform.getId())) return false;
        var result = heartbeat.registration;
        try {
            return result.get(350, TimeUnit.MILLISECONDS) && result == heartbeat.registration
                && heartbeat == heartbeats.get(platform.getPlatformId());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException ignored) {
            return false;
        }
    }

    /** To 通常是平台编号，也兼容本地编号。多个上级可共用本地编号，最终由本次 Call-ID 判定。 */
    void completeRegistration(String userId, String callId, int status, boolean authenticationRejected, Consumer<String> onUpdated) {
        var direct = heartbeats.get(userId);
        if (direct != null && completeRegistration(userId, direct, callId, status, authenticationRejected, onUpdated)) return;
        for (var entry : heartbeats.entrySet()) {
            var heartbeat = entry.getValue();
            if (userId.equals(heartbeat.localClientId)
                && completeRegistration(entry.getKey(), heartbeat, callId, status, authenticationRejected, onUpdated)) return;
        }
    }

    private boolean completeRegistration(String key, Heartbeat heartbeat, String callId, int status,
                                         boolean authenticationRejected, Consumer<String> onUpdated) {
        // 与发送、撤销和超时使用同一把锁，快速回包也要等发送返回并保存 Call-ID。
        synchronized (heartbeat) {
            if (heartbeats.get(key) != heartbeat || !callId.equals(heartbeat.registerCallId)) return false;
            heartbeat.registerCallId = null;
            if (cascadePlatformManager.completeRegistration(heartbeat.rowId, key, heartbeat.localClientId, status)) {
                heartbeat.authenticationRejected = authenticationRejected;
                heartbeat.registration.complete(status == CascadeConstant.RegisterStatus.ONLINE);
                onUpdated.accept(key);
            } else {
                heartbeat.registration.complete(false);
            }
            return true;
        }
    }

    private void scheduleRegisterTimeoutCheck(CascadePlatformDTO platform, Heartbeat heartbeat, long attempt, String callId) {
        long timeout = Math.max(0L, registerTimeoutSeconds);
        executor.schedule(() -> {
            synchronized (heartbeat) {
                try {
                    if (heartbeats.get(platform.getPlatformId()) != heartbeat || heartbeat.registerAttempt != attempt) return;
                    heartbeat.registerCallId = null;
                    heartbeat.registration.complete(false);
                    CascadePlatformDTO current = cascadePlatformManager.getById(platform.getId());
                    if (current != null && Objects.equals(current.getRegisterStatus(), CascadeConstant.RegisterStatus.REGISTERING)) {
                        log.warn("级联注册响应超时: platformId={}, localClientId={}, callId={}, timeout={}s",
                            platform.getPlatformId(), platform.getLocalClientId(), callId, timeout);
                        cascadePlatformManager.updateRegisterStatus(platform.getId(), CascadeConstant.RegisterStatus.FAILED);
                    }
                } catch (Exception e) {
                    log.warn("级联注册超时检查失败: platformId={}, callId={}, err={}",
                        platform.getPlatformId(), callId, e.getMessage());
                }
            }
        }, timeout, TimeUnit.SECONDS);
    }

    /** Three missing acknowledgements mean the upper registration is no longer usable. */
    private void doKeepalive(CascadePlatformDTO platform, Heartbeat heartbeat, PeriodicTask task) {
        synchronized (heartbeat) {
            if (heartbeats.get(platform.getPlatformId()) != heartbeat || heartbeat.keepaliveTask != task) return;
            try {
                var current = cascadePlatformManager.getById(platform.getId());
                if (current == null || !Objects.equals(current.getEnabled(), 1)) return;
                int status = current.getRegisterStatus() == null ? CascadeConstant.RegisterStatus.OFFLINE : current.getRegisterStatus();
                if (status == CascadeConstant.RegisterStatus.REGISTERING) return;
                if (status != CascadeConstant.RegisterStatus.ONLINE) {
                    heartbeat.pending = null;
                    heartbeat.misses = 0;
                    doRegister(current, heartbeat);
                    return;
                }
                if (heartbeat.pending != null) {
                    if (!heartbeat.pending.isDone()) return;
                    heartbeat.misses = heartbeat.pending.getNow(false) ? 0 : heartbeat.misses + 1;
                    if (heartbeat.misses >= MISSED_HEARTBEATS) {
                        heartbeat.pending = null;
                        heartbeat.misses = 0;
                        log.warn("Cascade heartbeat acknowledgement repeatedly missing: platformId={}", platform.getPlatformId());
                        doRegister(current, heartbeat);
                        return;
                    }
                }
                heartbeat.pending = keepaliveSender.send(cascadeDeviceSupplier.buildFromDevice(current),
                    cascadeDeviceSupplier.buildToDevice(current));
            } catch (Exception e) {
                heartbeat.pending = java.util.concurrent.CompletableFuture.completedFuture(false);
                log.warn("级联保活失败: platformId={}, type={}", platform.getPlatformId(), e.getClass().getSimpleName());
            }
        }
    }

    private void cancel(PeriodicTask task) {
        if (task != null && task.future != null) {
            task.future.cancel(false);
        }
    }

    void setRegisterTimeoutSeconds(long registerTimeoutSeconds) {
        this.registerTimeoutSeconds = registerTimeoutSeconds;
    }

    /** 收齐所有启用平台后再调整任务，避免把残缺的分页结果当作完整列表。 */
    private List<CascadePlatformDTO> loadEnabledPlatforms(CascadePlatformDTO query) {
        int pageSize = 200;
        var first = cascadePlatformManager.getPage(query, 1, pageSize);
        long total = first.getTotal();
        var platforms = new java.util.ArrayList<>(first.getRecords());
        for (int number = 2; number <= first.getPages(); number++) {
            var page = cascadePlatformManager.getPage(query, number, pageSize);
            if (page.getTotal() != total || page.getRecords().isEmpty()) {
                throw new IllegalStateException("级联平台分页期间总数变化或后续页为空");
            }
            platforms.addAll(page.getRecords());
        }
        if (platforms.size() != total || platforms.stream().map(CascadePlatformDTO::getId).distinct().count() != total) {
            throw new IllegalStateException("级联平台分页结果缺失或重复");
        }
        return platforms;
    }
}
