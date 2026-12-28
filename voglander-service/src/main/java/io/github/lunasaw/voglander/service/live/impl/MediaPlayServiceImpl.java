package io.github.lunasaw.voglander.service.live.impl;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaAdmissions;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Operation;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeLiveSource;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.Assert;

import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.embedded.EmbeddedZlmProcess;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaSessionDTO;
import io.github.lunasaw.voglander.manager.domaon.media.MediaEstablishmentRecovery;
import io.github.lunasaw.voglander.manager.domaon.media.MediaEstablishmentRecovery.Attempt;
import io.github.lunasaw.voglander.manager.domaon.media.MediaEstablishmentRecovery.Step;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolHandler.EstablishmentRecovery;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolHandler.EstablishmentRecovery.RtpClose;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil.Fence;
import io.github.lunasaw.voglander.service.live.CloudRecordingService;
import io.github.lunasaw.voglander.service.live.RecordingReference;
import io.github.lunasaw.voglander.service.live.CaptureReferences;
import io.github.lunasaw.voglander.service.live.CaptureReferences.Receipt;
import io.github.lunasaw.voglander.service.live.LiveSessionInfo;
import io.github.lunasaw.voglander.service.live.LiveStreamRegistry;
import io.github.lunasaw.voglander.service.live.LiveStreamRegistry.ReadyFuture;
import io.github.lunasaw.voglander.service.live.LiveStreamRegistry.Snapshot;
import io.github.lunasaw.voglander.service.live.dto.LivePlayDTO;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;
import io.github.lunasaw.voglander.service.live.protocol.MediaEstablishContext;
import io.github.lunasaw.voglander.service.live.protocol.MediaEstablishResult;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolHandler;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolHandler.SourceReadiness;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolRouter;
import io.github.lunasaw.voglander.service.live.protocol.MediaTerminateContext;
import io.github.lunasaw.voglander.service.sse.SseEvent;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.entity.MediaOnlineStatus;
import io.github.lunasaw.zlm.entity.PlayUrl;
import io.github.lunasaw.zlm.entity.ServerResponse;
import io.github.lunasaw.zlm.entity.req.MediaReq;
import io.github.lunasaw.zlm.node.NodeSupplier;
import io.github.lunasaw.zlm.node.service.NodeService;
import lombok.extern.slf4j.Slf4j;
import io.github.lunasaw.voglander.service.live.RecordRange;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.time.Duration;

/**
 * 媒体播放编排服务实现（直播）。
 *
 * @author luna
 */
@Slf4j
@Service
public class MediaPlayServiceImpl implements CaptureReferences.Source, RecordingReference {

    /** ZLM 收流 app（直播流统一落在 rtp 应用下） */
    private static final String  ZLM_APP             = MediaSessionConstant.ZLM_APP;
    /** 首播等待流就绪超时（秒）。需 &lt; LOCK_HOLD_SEC(20)。8s 对 ffmpeg/真实摄像头冷启动偏紧，取 15s 留足余量 */
    private static final int     FUTURE_TIMEOUT_SEC  = 15;
    private static final long    MEDIA_RECHECK_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    /** 会话保活 TTL（秒） */
    private static final long    KEEPALIVE_SEC       = 3600;
    /** 分布式锁持有时间（秒），需大于首播全流程耗时 */
    private static final int     LOCK_HOLD_SEC       = 20;
    /** 获取锁等待时间（秒） */
    private static final int     LOCK_WAIT_SEC       = 3;
    /**
     * refCount 归零后延迟回收窗口（秒）。
     * <p>
     * 必须 &gt; GC 间隔（{@link io.github.lunasaw.voglander.service.live.LiveSessionGcService} 的 60s），
     * 否则 key 常在 GC tick 前过期 → {@code drainPendingClose} 扫不到 → 永不真实关流。取 90s 保证至少一次 tick 命中；
     * TTL 仅作多节点兜底，不再是回收主路径。
     */
    private static final int     PENDING_CLOSE_SEC   = 90;

    private static final String  LOCK_PREFIX         = "live:lock:";
    private static final String  PENDING_CLOSE_PREFIX = "live:pending_close:";
    /** 关流去重锁前缀。ZLM onStreamChanged(regist=false) 按 schema(hls/rtmp/fmp4/ts/rtsp) 各回调一次，
     *  5 个 hook 线程并发进 closeStream，靠本锁收敛为单次真实收尾，其余直接短路。 */
    private static final String  CLOSE_LOCK_PREFIX   = "live:close:";
    /** 关流锁持有时间（秒）：覆盖单次 closeRtpServer + sendBye + forceClose 全流程。 */
    private static final int     CLOSE_LOCK_HOLD_SEC = 10;

    @Autowired(required = false)
    private RegionalMediaAdmissions regional;
    @Autowired(required = false)
    private io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed.ManagedSettings managedSettings;
    @Autowired(required = false)
    private CloudRecordingService cloudRecordingService;
    @Autowired(required = false)
    private EmbeddedZlmProcess embeddedZlm;

    @Autowired
    private CaptureReferences captureReferences;

    @Autowired
    private NodeService                 nodeService;
    @Autowired
    private NodeSupplier                nodeSupplier;
    @Autowired
    private MediaSessionManager         mediaSessionManager;
    @Autowired
    private LiveStreamRegistry          liveStreamRegistry;
    @Autowired
    private MediaProtocolRouter         mediaProtocolRouter;
    @Autowired
    private RedisLockUtil               redisLockUtil;
    @Autowired
    private SseEventBus                 sseEventBus;
    @Autowired
    private StringRedisTemplate         stringRedisTemplate;
    @Autowired
    @Qualifier("scheduledExecutorService")
    private Executor                    mediaProbeExecutor;
    @Autowired
    private io.github.lunasaw.voglander.manager.manager.DeviceChannelManager deviceChannelManager;

    /**
     * 复用前可选探活开关（默认关闭，不污染热路径）。
     * <p>
     * 开启后，命中 ACTIVE 缓存的复用分支返回前会按会话原节点向 ZLM {@code isMediaOnline} 探活一次，
     * 应对"S1 下线回调 + S2 GC 对账都还没跑到、但缓存已死"的极小窗口。每次复用加一次 ZLM 往返，
     * 对延迟敏感场景默认不开；S1（秒级）+ S2（分钟级）已覆盖绝大多数死流。
     * </p>
     */
    @Value("${live.reuse-verify-enabled:false}")
    private boolean                     reuseVerifyEnabled;

    @Override
    public LivePlayDTO startLive(LiveStartDTO dto) {
        return establish(dto, null, null, null, false);
    }

    @Override
    public LivePlayDTO startPlayback(LiveStartDTO dto, String startTime, String endTime) {
        RecordRange.parse(startTime, endTime);
        return establish(dto, startTime, endTime, null, false);
    }

    @Override
    public CascadeLiveSource.Stream startRegionalGbCascade(LiveStartDTO dto, String start, String end) {
        return startCascadeRelay(dto, start, end, true);
    }

    @Override
    public CascadeLiveSource.Stream startGbCascadeLive(LiveStartDTO dto) {
        return startCascadeRelay(dto, null, null, false);
    }

    @Override
    public CascadeLiveSource.Stream startGbCascadeArchive(LiveStartDTO dto, String start, String end) {
        Assert.hasText(start, "回放开始时间不能为空");
        return startCascadeRelay(dto, start, end, false);
    }

    @Override
    public CascadeLiveSource.Stream startGbCascadeArchive(LiveStartDTO dto, String start, String end,
        CascadeLiveSource.ArchiveOptions options) {
        Assert.hasText(start, "录像开始时间不能为空");
        return startCascadeRelay(dto, start, end, false, Objects.requireNonNull(options));
    }

    private CascadeLiveSource.Stream startCascadeRelay(LiveStartDTO dto, String start, String end, boolean requireGoverned) {
        return startCascadeRelay(dto, start, end, requireGoverned, null);
    }

    private CascadeLiveSource.Stream startCascadeRelay(LiveStartDTO dto, String start, String end, boolean requireGoverned,
        CascadeLiveSource.ArchiveOptions options) {
        if (start != null) RecordRange.parse(start, end);
        var pinned = new java.util.concurrent.atomic.AtomicReference<ZlmNode>();
        LivePlayDTO playback = establish(dto, start, end, pinned, requireGoverned, null, options);
        ZlmNode node = pinned.get();
        if (node == null) {
            closeStream(playback.getStreamId());
            throw new ServiceException(ServiceExceptionEnum.LIVE_NODE_UNAVAILABLE);
        }
        return new CascadeLiveSource.Stream(node.getHost(), node.getSecret(), "__defaultVhost__", ZLM_APP,
            playback.getStreamId(), () -> closeStream(playback.getStreamId()), start == null ? null : playback.getCallId());
    }

    private static final class Capture {
        final CaptureReferences.Owner owner;
        java.util.function.Consumer<Receipt> beforeAcquire;
        Receipt receipt;
        LiveSessionInfo session;

        Capture(CaptureReferences.Owner owner) {
            this.owner = owner;
        }
    }

    @Override
    public LivePlayDTO acquire(LiveStartDTO dto, CaptureReferences.Owner owner, java.util.function.Consumer<Receipt> beforeAcquire) {
        var capture = new Capture(owner);
        capture.beforeAcquire = Objects.requireNonNull(beforeAcquire);
        return establish(dto, null, null, null, false, capture);
    }

    @Override
    public boolean renew(String streamId, String acquisition, CaptureReferences.Owner owner) {
        var renewed = new java.util.concurrent.atomic.AtomicBoolean();
        withStreamLock(streamId, token -> {
            var receipt = captureRegistry().findReceipt(streamId, acquisition);
            if (receipt == null || !owner.equals(receipt.owner())) return;
            var row = mediaSessionManager.getByStreamId(streamId);
            if (!receipt.matches(row, liveStreamRegistry.getSession(streamId)) || hasRecovery(row)) return;
            renewLocked(streamId);
            renewed.set(true);
        });
        return renewed.get();
    }

    @Override
    public void release(String streamId, String acquisition, CaptureReferences.Owner owner) {
        withStreamLock(streamId, token -> {
            var receipt = captureRegistry().findReceipt(streamId, acquisition);
            if (receipt == null) return;
            if (!owner.equals(receipt.owner())) throw new ServiceException(ServiceExceptionEnum.STREAM_NOT_READY);
            consumeCapture(receipt, redisLockUtil.fence(LOCK_PREFIX + streamId, token), false);
            if (captureRegistry().findReceipt(streamId, acquisition) != null) {
                throw new ServiceException(ServiceExceptionEnum.STREAM_NOT_READY);
            }
        });
    }

    @Override
    public CaptureReferences.Borrowed borrow(LiveStartDTO dto, CaptureReferences.Owner owner) {
        Capture capture = new Capture(owner);
        LivePlayDTO play = establish(dto, null, null, null, false, capture);
        return new CaptureReferences.Borrowed(play, capture.session,
            () -> releaseCapture(play.getStreamId(), capture));
    }

    private LivePlayDTO establish(LiveStartDTO dto, String startTime, String endTime,
        java.util.concurrent.atomic.AtomicReference<ZlmNode> relayNode, boolean requireGoverned) {
        return establish(dto, startTime, endTime, relayNode, requireGoverned, null);
    }

    private LivePlayDTO establish(LiveStartDTO dto, String startTime, String endTime,
        java.util.concurrent.atomic.AtomicReference<ZlmNode> relayNode, boolean requireGoverned, Capture capture) {
        return establish(dto, startTime, endTime, relayNode, requireGoverned, capture, null);
    }

    private LivePlayDTO establish(LiveStartDTO dto, String startTime, String endTime,
        java.util.concurrent.atomic.AtomicReference<ZlmNode> relayNode, boolean requireGoverned, Capture capture,
        CascadeLiveSource.ArchiveOptions options) {
        boolean cascade = relayNode != null;
        Assert.notNull(dto, "直播请求不能为空");
        Assert.hasText(dto.getDeviceId(), "deviceId不能为空");
        Assert.hasText(dto.getChannelId(), "channelId不能为空");

        // 校验设备和通道是否存在
        io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO channel =
            deviceChannelManager.getDtoByDeviceId(dto.getDeviceId(), dto.getChannelId());
        if (channel == null) {
            throw new ServiceException(ServiceExceptionEnum.PARAM_ERROR,
                "通道不存在: deviceId=" + dto.getDeviceId() + ", channelId=" + dto.getChannelId());
        }

        boolean playback = startTime != null;
        boolean recovery = !playback && dto.isRecover();
        String type = playback ? MediaSessionConstant.Type.PLAYBACK : MediaSessionConstant.Type.PLAY;
        boolean managed = managedSettings != null && managedSettings.sends(dto.getDeviceId(), dto.getChannelId());
        String streamId = managed ? "gb_managed_" + java.util.UUID.randomUUID().toString().replace("-", "")
            : cascade ? "gb_cascade_" + java.util.UUID.randomUUID().toString().replace("-", "")
            : playback ? "gb_back_" + java.util.UUID.randomUUID().toString().replace("-", "")
            : buildLiveStreamId(dto.getDeviceId(), dto.getChannelId());
        String lockKey = LOCK_PREFIX + streamId;
        String lockValue = redisLockUtil.generateLockValue();

        boolean locked = Boolean.TRUE.equals(redisLockUtil.tryLock(lockKey, lockValue, LOCK_HOLD_SEC, LOCK_WAIT_SEC));
        if (!locked) {
            // 持锁者可能正在回收，缓存中的 ACTIVE 在实际收尾结束前仍可见，不能无锁复用。
            throw new ServiceException(recovery
                ? ServiceExceptionEnum.STREAM_NOT_READY : ServiceExceptionEnum.LIVE_INVITE_TIMEOUT);
        }

        RegionalMediaAdmissions.Claim claim = null;
        boolean established = false;
        boolean interrupted = false;
        boolean releaseClaim = true;
        try {
            Fence fence = redisLockUtil.fence(lockKey, lockValue);
            // 1. 多路复用：已有 ACTIVE 会话直接复用，秒返回
            MediaSessionDTO owner = mediaSessionManager.getByStreamId(streamId);
            if (hasRecovery(owner)) throw new ServiceException(ServiceExceptionEnum.STREAM_NOT_READY);
            Snapshot previous = establishment().getSnapshot(streamId);
            LiveSessionInfo existing = previous.info();
            if (existing != null && isActive(existing.getStatus())) {
                Boolean online = recovery || reuseVerifyEnabled ? probeExistingStream(existing, streamId) : Boolean.TRUE;
                if (recovery && online == null) {
                    throw new ServiceException(ServiceExceptionEnum.LIVE_NODE_UNAVAILABLE);
                }
                if (Boolean.FALSE.equals(online)) {
                    if (!tryCloseStream(streamId, "stale_media")) {
                        throw new ServiceException(ServiceExceptionEnum.STREAM_NOT_READY);
                    }
                    previous = establishment().getSnapshot(streamId);
                } else {
                    if (capture != null && capture.owner.attempt() > 1) {
                        reconcileCaptures(streamId, fence);
                    }
                    return reuse(streamId, owner, previous, lockValue, fence, capture);
                }
            }

            // 2. 选节点（负载均衡），亲和由 nodeServerId 持久化承载
            boolean governed = regional != null && regional.governed(dto.getDeviceId());
            if (requireGoverned && !governed) throw new ServiceException(ServiceExceptionEnum.LIVE_NODE_UNAVAILABLE);
            if (governed) {
                try {
                    claim = regional.reserve(streamId, dto.getDeviceId(), cascade
                        ? Set.of(Operation.GB_RECEIVE, Operation.GB_SEND) : Set.of(Operation.GB_RECEIVE));
                } catch (IllegalStateException ex) {
                    throw new ServiceException(ServiceExceptionEnum.LIVE_NODE_UNAVAILABLE, ex.getMessage());
                }
            }
            ZlmNode node = claim != null ? RegionalMediaAdmissions.asZlmNode(claim.node()) : selectNode();
            if (node == null) {
                throw new ServiceException(ServiceExceptionEnum.LIVE_NODE_UNAVAILABLE);
            }

            // 3. 按设备协议解析媒体协议处理器（S5：新增协议只需新增 handler，本编排零改动）
            MediaProtocolHandler handler = mediaProtocolRouter.resolveForDevice(dto.getDeviceId());
            if (handler == null) {
                throw new ServiceException(ServiceExceptionEnum.PARAM_ERROR, "设备无对应媒体协议处理器: " + dto.getDeviceId());
            }

            if (playback && !handler.supportsPlayback()) {
                throw new ServiceException(ServiceExceptionEnum.PARAM_ERROR, "当前只支持 GB28181 录像回放");
            }

            // 4. 预写 INVITING 占位会话（callId 暂用 streamId，建流成功后回填真实 callId）
            Long placeholderId = writePlaceholder(streamId, dto, node.getServerId(), type);

            // 5. 先注册等待项，避免 onStreamChanged 先到。
            ReadyFuture future = new ReadyFuture(handler instanceof SourceReadiness);
            String realCallId = null;
            boolean acquiring = false;
            boolean sourceRequested = false;
            var openedPort = new java.util.concurrent.atomic.AtomicInteger();
            var openRejected = new java.util.concurrent.atomic.AtomicBoolean();
            var inviteRequested = new java.util.concurrent.atomic.AtomicBoolean();
            try {
                liveStreamRegistry.registerFuture(streamId, node.getServerId(), ZLM_APP, future);
                MediaEstablishContext establishCtx = MediaEstablishContext.builder()
                    .node(node)
                    .streamId(streamId)
                    .deviceId(dto.getDeviceId())
                    .channelId(dto.getChannelId())
                    .streamMode(dto.getStreamMode())
                    .playbackStart(startTime)
                    .playbackEnd(endTime)
                    .archiveOptions(options)
                    .preferNodeAddress(claim != null)
                    .rtpPortOpened(openedPort::set)
                    .rtpOpenRejected(() -> openRejected.set(true))
                    .inviteRequested(() -> inviteRequested.set(true))
                    .build();
                sourceRequested = true;
                MediaEstablishResult result = handler.establish(establishCtx);
                if (result == null || !result.isSuccess()) {
                    throw new ServiceException(ServiceExceptionEnum.LIVE_INVITE_TIMEOUT.getCode(),
                        result == null ? "建流失败" : result.getFailReason());
                }
                realCallId = result.getCallId();
                if (result.getRtpPort() != null) openedPort.set(result.getRtpPort());
                if (realCallId != null && !realCallId.isBlank()) {
                    try {
                        mediaSessionManager.backfillCallIdByStreamId(streamId, realCallId, placeholderId);
                    } catch (Exception e) {
                        log.warn("回填真实 callId 失败, streamId={}: {}", streamId, e.getMessage());
                    }
                }

                awaitMedia(future, handler, establishCtx, result);
                if (!redisLockUtil.renew(lockKey, lockValue, LOCK_HOLD_SEC)) {
                    throw new ServiceException(ServiceExceptionEnum.STREAM_NOT_READY);
                }
                if (claim != null) {
                    try {
                        regional.activate(claim);
                    } catch (RuntimeException ex) {
                        throw new ServiceException(ServiceExceptionEnum.LIVE_NODE_UNAVAILABLE, "媒体预留未能确认");
                    }
                }

                PlayUrl playUrl = fetchPlayUrls(node, streamId);
                LiveSessionInfo info = new LiveSessionInfo();
                info.setNodeServerId(node.getServerId());
                info.setSdpIp(result.getSdpIp());
                info.setRtpPort(result.getRtpPort() == null ? 0 : result.getRtpPort());
                info.setStatus(MediaSessionConstant.Status.ACTIVE);
                info.setSessionType(type);
                info.setCallId(realCallId);
                info.setCreateMs(System.currentTimeMillis());
                info.setEstablishmentId(lockValue);
                info.setPlayUrlsJson(playUrl == null ? null : JSON.toJSONString(playUrl));
                MediaSessionDTO current = mediaSessionManager.getByStreamId(streamId);
                if (!isEstablishing(current, placeholderId, node)) {
                    throw new ServiceException(ServiceExceptionEnum.STREAM_NOT_READY);
                }
                acquiring = true;
                long ref = confirmReference(streamId, previous, info, lockValue, fence, current, capture);
                LivePlayDTO response = buildDTO(streamId, info, ref);
                if (cascade) relayNode.set(node);
                else if (capture == null || capture.beforeAcquire == null) reconcileRecording(node.getServerId(), streamId);
                established = true;
                if (future.isFromHook()) publishReady(streamId);
                forgetReferenceReceipt(streamId, lockValue);
                log.info("直播首播建立成功, streamId={}, node={}, rtpPort={}", streamId, node.getServerId(),
                    result.getRtpPort());
                return response;
            } catch (InterruptedException e) {
                interrupted = true;
                releaseClaim = false;
                var failure = new ServiceException(ServiceExceptionEnum.STREAM_NOT_READY, e.getMessage());
                recoverFailedStart(streamId, node, handler, placeholderId, realCallId, openedPort.get() > 0 ? openedPort.get() : null, future,
                    lockValue, acquiring, sourceRequested && !openRejected.get(), inviteRequested.get(), claim, failure);
                throw failure;
            } catch (RuntimeException e) {
                releaseClaim = false;
                recoverFailedStart(streamId, node, handler, placeholderId, realCallId, openedPort.get() > 0 ? openedPort.get() : null, future,
                    lockValue, acquiring, sourceRequested && !openRejected.get(), inviteRequested.get(), claim, e);
                if (e instanceof ServiceException serviceError
                    && Objects.equals(serviceError.getCode(), ServiceExceptionEnum.LIVE_NO_RTP.getCode())) {
                    sseEventBus.publish(new SseEvent("live.failed", Map.of("streamId", streamId, "reason", "no_rtp")));
                }
                throw e;
            }
        } finally {
            try {
                releaseEstablishment(established || !releaseClaim ? null : claim, lockKey, lockValue);
            } finally {
                // Redis 和数据库清理也可能响应中断，等释放完本次资源再传回中断信号。
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    private void awaitMedia(ReadyFuture future, MediaProtocolHandler handler,
                            MediaEstablishContext context, MediaEstablishResult result) throws InterruptedException {
        try {
            if (handler instanceof SourceReadiness source) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(FUTURE_TIMEOUT_SEC);
                future.mediaSignal().get(FUTURE_TIMEOUT_SEC, TimeUnit.SECONDS);
                while (!future.isDone()) {
                    boolean ready = checkSourceWithinDeadline(source, context, result, deadline);
                    long remaining = remainingMediaWait(deadline);
                    if (ready) {
                        future.confirmFromHook();
                        break;
                    }
                    TimeUnit.NANOSECONDS.sleep(Math.min(remaining, MEDIA_RECHECK_NANOS));
                }
                future.get();
            } else {
                future.get(FUTURE_TIMEOUT_SEC, TimeUnit.SECONDS);
            }
        } catch (TimeoutException e) {
            throw new ServiceException(ServiceExceptionEnum.LIVE_NO_RTP, "等待 RTP 媒体超时（15 秒）");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof TimeoutException) {
                throw new ServiceException(ServiceExceptionEnum.LIVE_NO_RTP, "等待 RTP 媒体超时（15 秒）");
            }
            throw new ServiceException(ServiceExceptionEnum.STREAM_NOT_READY, e.getMessage());
        }
    }

    private boolean checkSourceWithinDeadline(SourceReadiness source, MediaEstablishContext context,
                                              MediaEstablishResult result, long deadline)
        throws InterruptedException, ExecutionException, TimeoutException {
        remainingMediaWait(deadline);
        FutureTask<Boolean> probe = new FutureTask<>(() -> source.isSourceReady(context, result));
        try {
            // The SDK's HTTP response timeout can exceed this attempt's entire media wait.
            mediaProbeExecutor.execute(probe);
            return probe.get(remainingMediaWait(deadline), TimeUnit.NANOSECONDS);
        } finally {
            probe.cancel(true);
        }
    }

    private long remainingMediaWait(long deadline) throws TimeoutException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new TimeoutException();
        }
        return remaining;
    }

    private LivePlayDTO reuse(String streamId, MediaSessionDTO owner, Snapshot previous, String attempt, Fence fence, Capture capture) {
        LiveSessionInfo existing = previous.info();
        try {
            long ref = confirmReference(streamId, previous, null, attempt, fence, owner, capture);
            if (capture == null || capture.beforeAcquire == null) reconcileRecording(existing.getNodeServerId(), streamId);
            LivePlayDTO result = buildDTO(streamId, existing, ref);
            forgetReferenceReceipt(streamId, attempt);
            return result;
        } catch (RuntimeException e) {
            Boolean rolledBack = rollbackReference(streamId, attempt, fence, e);
            if (rolledBack == null && owner != null && Objects.equals(owner.getCallId(), existing.getCallId())) {
                rememberRecovery(owner.getId(), streamId, owner.getNodeServerId(),
                    new Attempt(attempt, false, true, null, false, null, Step.CONFIRMED, Step.CONFIRMED), e);
            }
            throw e;
        }
    }

    private LiveStreamRegistry.Establishment establishment() {
        if (liveStreamRegistry instanceof LiveStreamRegistry.Establishment registry) {
            return registry;
        }
        throw new ServiceException(ServiceExceptionEnum.STREAM_NOT_READY);
    }

    private long confirmReference(String streamId, Snapshot previous, LiveSessionInfo first, String attempt, Fence fence,
                                  MediaSessionDTO row, Capture capture) {
        if (capture != null) {
            LiveSessionInfo info = capture.session = first == null ? previous.info() : first;
            if (row != null && row.getId() != null && !hasRecovery(row)) {
                var receipt = new Receipt(capture.owner, streamId, row.getId(), info.getCallId(),
                    info.getNodeServerId(), info.getEstablishmentId(), attempt);
                if (receipt.matches(row, info)) capture.receipt = receipt;
            }
            if (capture.beforeAcquire != null) {
                if (capture.receipt == null) throw new ServiceException(ServiceExceptionEnum.STREAM_NOT_READY);
                capture.beforeAcquire.accept(capture.receipt);
            }
        }
        long ref = capture != null && capture.receipt != null
            ? captureRegistry().acquireCapture(capture.receipt, previous, first, fence, KEEPALIVE_SEC)
            : establishment().acquire(streamId, previous, first, attempt, fence, KEEPALIVE_SEC);
        if (ref < 1) throw new ServiceException(ServiceExceptionEnum.STREAM_NOT_READY);
        return ref;
    }

    private CaptureReferences.Registry captureRegistry() {
        if (liveStreamRegistry instanceof CaptureReferences.Registry registry) return registry;
        throw new ServiceException(ServiceExceptionEnum.STREAM_NOT_READY);
    }

    private void releaseCapture(String streamId, Capture capture) {
        withStreamLock(streamId, token -> {
            if (capture.receipt == null) {
                // Legacy sessions lack a generation. Preserve normal paired close only for the identical snapshot.
                if (capture.session.equals(liveStreamRegistry.getSession(streamId))) releaseLocked(streamId);
            } else {
                consumeCapture(capture.receipt, redisLockUtil.fence(LOCK_PREFIX + streamId, token), false);
            }
        });
    }

    /** Candidate listing is advisory. Under the original lock, re-read both sides before each consumption. */
    public void reconcileCaptures(String streamId) {
        try {
            var candidates = captureRegistry().captures(streamId);
            if (candidates.isEmpty()) return;
            String key = LOCK_PREFIX + streamId;
            String token = redisLockUtil.generateLockValue();
            if (!Boolean.TRUE.equals(redisLockUtil.lock(key, token, LOCK_HOLD_SEC))) return;
            try {
                reconcileCaptures(candidates, redisLockUtil.fence(key, token));
            } finally {
                redisLockUtil.unLock(key, token);
            }
        } catch (RuntimeException error) {
            log.warn("跳过本轮采集引用回收, streamId={}", streamId);
        }
    }

    private void reconcileCaptures(String streamId, Fence fence) {
        try {
            reconcileCaptures(captureRegistry().captures(streamId), fence);
        } catch (RuntimeException error) {
            log.warn("采集引用等待下轮对账, streamId={}", streamId);
        }
    }

    private void reconcileCaptures(List<Receipt> candidates, Fence fence) {
        for (Receipt receipt : candidates) {
            try {
                consumeCapture(receipt, fence, true);
            } catch (RuntimeException failure) {
                log.warn("无法核对采集引用, streamId={}", receipt.streamId());
            }
        }
    }

    private void consumeCapture(Receipt receipt, Fence fence, boolean recovering) {
        var row = mediaSessionManager.getByStreamId(receipt.streamId());
        var snapshot = establishment().getSnapshot(receipt.streamId());
        if (!receipt.matches(row, snapshot.info()) || hasRecovery(row)) return;
        if (recovering && !captureReferences.retired(receipt.owner(), row)) return;
        long left = captureRegistry().releaseCapture(receipt, snapshot, fence, KEEPALIVE_SEC, PENDING_CLOSE_SEC);
        if (left == 0) reconcileRecording(receipt.node(), receipt.streamId());
    }

    private Boolean rollbackReference(String streamId, String attempt, Fence fence, RuntimeException error) {
        // Retry only the idempotent rollback of this exact receipt, never the acquisition or the SIP command.
        for (int attemptNumber = 0; attemptNumber < 2; attemptNumber++) {
            try {
                return establishment().rollbackAcquire(streamId, attempt, fence, PENDING_CLOSE_SEC);
            } catch (RuntimeException cleanup) {
                error.addSuppressed(cleanup);
                if (attemptNumber == 0 && (cleanup instanceof org.springframework.dao.TransientDataAccessException
                    || cleanup instanceof org.springframework.data.redis.RedisConnectionFailureException)) {
                    continue;
                }
                log.warn("补偿直播引用失败, streamId={}", streamId, cleanup);
                break;
            }
        }
        return null;
    }

    private void forgetReferenceReceipt(String streamId, String attempt) {
        try {
            establishment().forgetAcquire(streamId, attempt);
        } catch (RuntimeException cleanup) {
            // The confirmed acquisition remains valid. Its receipt has a finite TTL.
            log.warn("清理直播确认回执失败, streamId={}", streamId, cleanup);
        }
    }

    private void publishReady(String streamId) {
        try {
            sseEventBus.publish(new SseEvent("live.ready", Map.of("streamId", streamId)));
        } catch (RuntimeException ex) {
            log.warn("通知直播就绪失败, streamId={}", streamId, ex);
        }
    }

    private void releaseEstablishment(RegionalMediaAdmissions.Claim pending, String lockKey, String lockValue) {
        try {
            if (pending != null) regional.release(pending);
        } finally {
            redisLockUtil.unLock(lockKey, lockValue);
        }
    }

    private static final HttpClient WHEP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @Override
    public String negotiateWebRtc(String streamId, String sdp) {
        if (!streamId.matches("[A-Za-z0-9_-]{1,160}") || sdp.length() > 32768 || !sdp.startsWith("v=0")) {
            throw new ServiceException(ServiceExceptionEnum.PARAM_ERROR, "无效的 WebRTC 请求");
        }
        LiveSessionInfo session = liveStreamRegistry.getSession(streamId);
        if (session == null || !isActive(session.getStatus())) {
            throw new ServiceException(ServiceExceptionEnum.LIVE_STREAM_NOT_FOUND);
        }
        ZlmNode node = nodeService.getAvailableNode(session.getNodeServerId());
        if (node == null) {
            node = nodeSupplier.getNode(session.getNodeServerId());
        }
        if (node == null || !node.isEnabled()) {
            throw new ServiceException(ServiceExceptionEnum.LIVE_NODE_UNAVAILABLE);
        }
        try {
            String host = node.getHost().replaceAll("/+$", "");
            var req = HttpRequest.newBuilder(URI.create(host + "/index/api/whep?app=" + ZLM_APP + "&stream=" + streamId))
                .header("Content-Type", "application/sdp")
                .timeout(Duration.ofSeconds(8))
                .POST(HttpRequest.BodyPublishers.ofString(sdp))
                .build();
            var response = WHEP.send(req, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 201 && response.body().startsWith("v=0")) {
                return response.body();
            }
            log.warn("ZLM 拒绝 WebRTC, streamId={}, http={}", streamId, response.statusCode());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("WebRTC 信令失败, streamId={}, reason={}", streamId, e.getClass().getSimpleName());
        }
        throw new ServiceException(ServiceExceptionEnum.STREAM_NOT_READY, "媒体节点未能建立 WebRTC 会话");
    }

    @Override
    public boolean stopLive(String streamId) {
        Assert.hasText(streamId, "streamId不能为空");
        withStreamLock(streamId, () -> releaseLocked(streamId));
        return true;
    }

    private void releaseLocked(String streamId) {
        if (hasFailedFirstStart(mediaSessionManager.getByStreamId(streamId))) return;
        LiveSessionInfo ending = liveStreamRegistry.getSession(streamId);
        // DECR 会在键不存在时创建零值引用。快照也可能只是过期，须确认会话已关闭。
        if (ending == null && isClosed(mediaSessionManager.getByStreamId(streamId))) {
            return;
        }
        long ref = liveStreamRegistry.decRef(streamId);
        if (ref > 0) {
            // 仍有观看者，保活
            renewLocked(streamId);
            return;
        }
        if (ending != null && MediaSessionConstant.Type.PLAYBACK.equals(ending.getSessionType())) {
            // Playback windows have unique stream IDs. Closing the last holder must terminate
            // the archive and release its RTP ports instead of waiting for the live reuse grace period.
            closeStream(streamId, "playback_stop");
            return;
        }
        if (ending != null) reconcileRecording(ending.getNodeServerId(), streamId);
        // 归零：标记延迟回收，真正 BYE 由 GC drainPendingClose 执行
        stringRedisTemplate.opsForValue().set(
            PENDING_CLOSE_PREFIX + streamId, "1", PENDING_CLOSE_SEC, TimeUnit.SECONDS);
        log.info("直播引用计数归零，标记延迟回收, streamId={}", streamId);
    }

    @Override
    public void closeIfIdle(String streamId) {
        Assert.hasText(streamId, "streamId不能为空");
        String lockKey = LOCK_PREFIX + streamId;
        String owner = redisLockUtil.generateLockValue();
        // GC 不等待繁忙的流。先持有建流锁，再由 closeStream 获取关流去重锁。
        if (!Boolean.TRUE.equals(redisLockUtil.lock(lockKey, owner, LOCK_HOLD_SEC))) {
            return;
        }
        try {
            String pending = PENDING_CLOSE_PREFIX + streamId;
            if (!Boolean.TRUE.equals(stringRedisTemplate.hasKey(pending))) {
                return;
            }
            long ref = liveStreamRegistry.getRef(streamId);
            if (ref == 0) {
                closeStream(streamId, "idle_gc");
            } else if (ref > 0) {
                stringRedisTemplate.delete(pending);
            }
        } finally {
            redisLockUtil.unLock(lockKey, owner);
        }
    }

    @Override
    public void closeOnNodeExit(MediaSessionDTO snapshot) {
        String streamId = snapshot.getStreamId();
        if (streamId == null || streamId.isBlank()) {
            mediaSessionManager.forceClose(snapshot.getId());
            return;
        }
        // 与下线回调保持相同顺序：先建流锁，再关流锁。节点已退出，不走协议终止路径。
        withStreamLock(streamId, () -> {
            String closeKey = CLOSE_LOCK_PREFIX + streamId;
            String owner = redisLockUtil.generateLockValue();
            if (!Boolean.TRUE.equals(redisLockUtil.lock(closeKey, owner, CLOSE_LOCK_HOLD_SEC))) {
                return;
            }
            try {
                if (!matchesExitingSession(snapshot, MediaSessionConstant.Status.ACTIVE)) {
                    return;
                }
                mediaSessionManager.forceClose(snapshot.getId());
                // 写库期间可能停顿超过锁租期。按流名删除引用、等待者和发布事件前再次确认归属。
                if (!matchesExitingSession(snapshot, MediaSessionConstant.Status.CLOSED)) {
                    return;
                }
                liveStreamRegistry.remove(streamId);
                sseEventBus.publish(new SseEvent("live.closed",
                    java.util.Map.of("streamId", streamId, "reason", "node_exited")));
            } finally {
                redisLockUtil.unLock(closeKey, owner);
            }
        });
    }

    private boolean matchesExitingSession(MediaSessionDTO snapshot, int expectedStatus) {
        MediaSessionDTO current = mediaSessionManager.getByStreamId(snapshot.getStreamId());
        if (current == null || hasRecovery(current) || !Objects.equals(expectedStatus, current.getStatus())
            || !Objects.equals(snapshot.getId(), current.getId())
            || !Objects.equals(snapshot.getNodeServerId(), current.getNodeServerId())
            || !Objects.equals(snapshot.getCallId(), current.getCallId())) {
            return false;
        }
        LiveSessionInfo cached = liveStreamRegistry.getSession(snapshot.getStreamId());
        return cached == null || (Objects.equals(snapshot.getNodeServerId(), cached.getNodeServerId())
            && Objects.equals(snapshot.getCallId(), cached.getCallId()));
    }

    private void withStreamLock(String streamId, Runnable action) {
        withStreamLock(streamId, ignored -> action.run());
    }

    private void withStreamLock(String streamId, java.util.function.Consumer<String> action) {
        String lockKey = LOCK_PREFIX + streamId;
        String owner = redisLockUtil.generateLockValue();
        if (!Boolean.TRUE.equals(redisLockUtil.tryLock(lockKey, owner, LOCK_HOLD_SEC, LOCK_WAIT_SEC))) {
            throw new ServiceException(ServiceExceptionEnum.STREAM_NOT_READY);
        }
        try {
            action.accept(owner);
        } finally {
            redisLockUtil.unLock(lockKey, owner);
        }
    }

    @Override
    public LivePlayDTO getLive(String streamId) {
        Assert.hasText(streamId, "streamId不能为空");
        LiveSessionInfo session = liveStreamRegistry.getSession(streamId);
        if (session == null) {
            throw new ServiceException(ServiceExceptionEnum.LIVE_STREAM_NOT_FOUND);
        }
        return buildDTO(streamId, session);
    }

    @Override
    public List<LivePlayDTO> listActiveLiveSessions(String deviceId) {
        List<MediaSessionDTO> sessions = deviceId == null || deviceId.isBlank()
            ? mediaSessionManager.getActiveSessions()
            : mediaSessionManager.getActiveSessionsByDevice(deviceId);
        List<LivePlayDTO> result = new ArrayList<>();
        for (MediaSessionDTO row : sessions) {
            String streamId = row.getStreamId();
            if (!MediaSessionConstant.Type.PLAY.equals(row.getSessionType()) || streamId == null || streamId.isBlank()) {
                continue;
            }
            // 查询后可能已经关流或复用同一 streamId，只展示与数据库同一次建流的详情。
            LiveSessionInfo info = liveStreamRegistry.getSession(streamId);
            if (info != null && isActive(info.getStatus()) && Objects.equals(row.getCallId(), info.getCallId())) {
                result.add(buildDTO(streamId, info));
            }
        }
        return result;
    }

    @Override
    public void keepAlive(String streamId) {
        Assert.hasText(streamId, "streamId不能为空");
        withStreamLock(streamId, () -> renewLocked(streamId));
    }

    private void renewLocked(String streamId) {
        if (hasFailedFirstStart(mediaSessionManager.getByStreamId(streamId))) return;
        liveStreamRegistry.keepAlive(streamId, KEEPALIVE_SEC);
        // 续约即取消延迟回收标记
        stringRedisTemplate.delete(PENDING_CLOSE_PREFIX + streamId);
    }

    @Override
    public void closeStream(String streamId) {
        closeStream(streamId, "idle_gc");
    }

    @Override
    public void closeStream(String streamId, String reason) {
        Assert.hasText(streamId, "streamId不能为空");
        tryCloseStream(streamId, reason);
    }

    @Override
    public void closeStreamFromNode(String streamId, String serverId, String reason) {
        Assert.hasText(streamId, "streamId不能为空");
        // 同一节点可立即重用 streamId。旧回调等待建流锁期间，原会话可能已被 GC 回收并重建。
        OfflineTarget target = offlineTarget(streamId, serverId, mediaSessionManager.getByStreamId(streamId));
        if (target == null) {
            return;
        }
        // 与建流时清理 stale_media 顺序一致：先持建流锁，再取关流锁。只在回调入口获取，避免重入。
        String lockKey = LOCK_PREFIX + streamId;
        String token = redisLockUtil.generateLockValue();
        if (!Boolean.TRUE.equals(redisLockUtil.tryLock(lockKey, token, LOCK_HOLD_SEC, LOCK_WAIT_SEC))) {
            log.warn("下线回调等待建流锁超时，跳过关流, streamId={}, serverId={}", streamId, serverId);
            return;
        }
        try {
            tryCloseWhen(streamId, reason, session -> target.matches(streamId, offlineTarget(streamId, serverId, session)));
        } finally {
            redisLockUtil.unLock(lockKey, token);
        }
    }

    @Override
    public void closeAfterOfflineProbe(ProbeTarget target) {
        // 慢探活不占用建流锁。返回后若流正忙，由下轮对账重新探活。
        String lockKey = LOCK_PREFIX + target.streamId();
        String owner = redisLockUtil.generateLockValue();
        if (!Boolean.TRUE.equals(redisLockUtil.lock(lockKey, owner, LOCK_HOLD_SEC))) {
            return;
        }
        try {
            tryCloseWhen(target.streamId(), "idle_gc", session -> matchesProbe(target, session));
        } finally {
            redisLockUtil.unLock(lockKey, owner);
        }
    }

    private boolean matchesProbe(ProbeTarget target, MediaSessionDTO session) {
        if (session == null || !isActive(session.getStatus())
            || target.sessionId() == null || !target.sessionId().equals(session.getId())
            || !target.serverId().equals(session.getNodeServerId())
            || target.callId() == null || target.callId().isBlank() || !target.callId().equals(session.getCallId())) {
            return false;
        }
        // 缓存过期仍需清理 DB 幽灵会话。缓存存在时不能误删另一通话的详情和引用。
        LiveSessionInfo cached = liveStreamRegistry.getSession(target.streamId());
        return cached == null || (isActive(cached.getStatus())
            && target.serverId().equals(cached.getNodeServerId())
            && target.callId().equals(cached.getCallId()));
    }

    private boolean tryCloseStream(String streamId, String sseReason) {
        return tryCloseWhen(streamId, sseReason, session -> true);
    }

    private boolean tryCloseWhen(String streamId, String reason, Predicate<MediaSessionDTO> canClose) {
        String sseReason = (reason == null || reason.isBlank()) ? "idle_gc" : reason;
        // 关流去重：ZLM 多 schema 并发回调下，仅首个抢到锁的线程执行真实收尾，其余短路。
        // 抢锁失败即视为"已有线程在关"，直接返回（幂等：真正的 BYE/forceClose 只发一次）。
        // 用单次非阻塞 lock（非 tryLock 退避重试），抢不到立即放弃。
        String closeLockKey = CLOSE_LOCK_PREFIX + streamId;
        String closeLockValue = redisLockUtil.generateLockValue();
        boolean closeLocked = Boolean.TRUE.equals(
            redisLockUtil.lock(closeLockKey, closeLockValue, CLOSE_LOCK_HOLD_SEC));
        if (!closeLocked) {
            log.debug("[closeStream] 已有线程在关流，跳过重复收尾, streamId={}, reason={}", streamId, sseReason);
            return false;
        }
        try {
            MediaSessionDTO session = mediaSessionManager.getByStreamId(streamId);
            if (hasRecovery(session) || !canClose.test(session)) {
                log.debug("忽略与当前会话不符的关流请求, streamId={}, reason={}", streamId, sseReason);
                return false;
            }
            // 旧版本重复停止可能留下零引用和待回收键。关流锁内复核，只清残留，不再发 BYE 和通知。
            if (isClosed(session) && liveStreamRegistry.getSession(streamId) == null) {
                clearStreamState(streamId);
                return true;
            }
            doCloseStream(streamId, sseReason, session);
            return true;
        } finally {
            redisLockUtil.unLock(closeLockKey, closeLockValue);
        }
    }

    private record OfflineTarget(Long sessionId, String node, String callId, boolean cached, String establishmentId) {
        boolean matches(String streamId, OfflineTarget current) {
            if (current == null || !Objects.equals(sessionId, current.sessionId)
                || !Objects.equals(node, current.node) || !Objects.equals(callId, current.callId)) {
                return false;
            }
            if (cached == current.cached) {
                return Objects.equals(establishmentId, current.establishmentId);
            }
            // 等锁期间缓存可能刚发布或已过期。仅同一行的真实 Call-ID 能跨过这段空窗，占位值不能。
            return sessionId != null && callId != null && !callId.isBlank() && !streamId.equals(callId);
        }
    }

    // DB 决定 BYE 目标，Redis 决定要清理的播放会话。允许单边快照，但二者同时存在时必须属于同一次通话。
    private OfflineTarget offlineTarget(String streamId, String serverId, MediaSessionDTO session) {
        LiveSessionInfo cached = liveStreamRegistry.getSession(streamId);
        if (cached == null && (session == null || isClosed(session))) {
            return null;
        }
        String node = session != null ? session.getNodeServerId() : cached.getNodeServerId();
        String callId = session != null ? session.getCallId() : cached.getCallId();
        if (serverId != null && !serverId.isBlank() && !serverId.equals(node)) {
            return null;
        }
        if (cached != null && (!Objects.equals(node, cached.getNodeServerId())
            || !Objects.equals(callId, cached.getCallId()))) {
            return null;
        }
        // 首播就绪时 INVITE 可能尚未应答。身份不包含会话状态、引用计数或心跳时间，兼容旧缓存无建流标识。
        return new OfflineTarget(session == null ? null : session.getId(), node, callId, cached != null,
            cached == null ? null : cached.getEstablishmentId());
    }

    private static boolean isClosed(MediaSessionDTO session) {
        return session != null && Integer.valueOf(MediaSessionConstant.Status.CLOSED).equals(session.getStatus());
    }

    /** 在关流锁内沿用刚核对的会话，不能再次按可复用的 streamId 选择终止目标。 */
    private void doCloseStream(String streamId, String sseReason, MediaSessionDTO session) {
        // 1. 协议特定收尾：关收流端 + 终止协议会话（GB28181: closeRtpServer + sendBye）。
        //    按设备协议解析 handler；解析失败（设备已删等）跳过协议收尾，不阻断后续幂等清理。
        if (session != null) {
            if (cloudRecordingService != null) cloudRecordingService.stop(session.getNodeServerId(), streamId);
            MediaProtocolHandler handler = mediaProtocolRouter.resolveForDevice(session.getDeviceId());
            if (handler != null) {
                ZlmNode node = null;
                if (session.getNodeServerId() != null) {
                    try {
                        node = nodeService.getAvailableNode(session.getNodeServerId());
                        if (node == null && regional != null) node = regional.registeredNode(session.getNodeServerId());
                    } catch (Exception e) {
                        log.warn("[closeStream] 解析会话节点失败, streamId={}: {}", streamId, e.getMessage());
                    }
                }
                try {
                    handler.terminate(MediaTerminateContext.builder()
                        .node(node)
                        .streamId(streamId)
                        .callId(session.getCallId())
                        .reason(sseReason)
                        .build());
                } catch (Exception e) {
                    log.warn("[closeStream] 协议收尾失败, streamId={}: {}", streamId, e.getMessage());
                }
            } else {
                log.warn("[closeStream] 无对应媒体���议处理器，跳过协议收尾, streamId={}, deviceId={}",
                    streamId, session.getDeviceId());
            }
        }

        // 2. 标会话 CLOSED
        if (session != null && session.getId() != null) {
            try {
                mediaSessionManager.forceClose(session.getId());
            } catch (Exception e) {
                log.warn("[closeStream] 标记会话 CLOSED 失败, streamId={}: {}", streamId, e.getMessage());
            }
        }

        if (regional != null) {
            try { regional.release(streamId); }
            catch (RuntimeException ex) { log.warn("区域媒体租约释放失败: streamId={}", streamId); }
        }

        // 3. SSE live.closed（reason 透传来源）+ 4. 清 Registry + 5. 删 pending_close key（幂等收尾，总是执行）
        sseEventBus.publish(new SseEvent("live.closed",
            java.util.Map.of("streamId", streamId, "reason", sseReason)));
        clearStreamState(streamId);
        log.info("[closeStream] 关流完成, streamId={}, reason={}", streamId, sseReason);
    }

    private void clearStreamState(String streamId) {
        liveStreamRegistry.remove(streamId);
        stringRedisTemplate.delete(PENDING_CLOSE_PREFIX + streamId);
    }

    // ================================
    // 私有辅助
    // ================================

    private void reconcileRecording(String node, String streamId) {
        if (cloudRecordingService != null) {
            cloudRecordingService.reconcile(node, streamId, () -> liveStreamRegistry.getRef(streamId) > 0);
        }
    }

    private String buildLiveStreamId(String deviceId, String channelId) {
        return "gb_live_" + deviceId + "_" + channelId;
    }

    private boolean isActive(Integer status) {
        return status != null && status == MediaSessionConstant.Status.ACTIVE;
    }

    /**
     * 选节点：负载均衡主选；主选不可用时按 weight 降序从候选 enabled 节点兜底（S6.1 故障转移）。
     * 节点亲和通过会话持久化的 nodeServerId 承载，首播按 LB 落点。
     */
    private ZlmNode selectNode() {
        ZlmNode primary = null;
        try {
            primary = nodeService.selectNode();
        } catch (Exception e) {
            log.warn("负载均衡选节点失败，尝试候选兜底: {}", e.getMessage());
        }
        if (primary != null) {
            return primary;
        }
        // 主选为空：按 weight 降序取候选 enabled 节点（单节点故障不再直接打断点播）
        List<ZlmNode> candidates = null;
        try {
            candidates = nodeSupplier.getNodes();
        } catch (Exception e) {
            log.warn("获取候选节点列表失败: {}", e.getMessage());
        }
        ZlmNode fallback = chooseNode(null, candidates);
        if (fallback != null) {
            log.warn("主选节点不可用，故障转移到候选节点: serverId={}, weight={}",
                fallback.getServerId(), fallback.getWeight());
        }
        return fallback;
    }

    /**
     * 节点选择纯逻辑（可单测）：主选命中即用；否则从候选按 weight 降序取首个 enabled。
     *
     * @param primary    负载均衡主选（可空）
     * @param candidates 候选节点列表（可空）
     * @return 选中节点，全不可用返回 null
     */
    static ZlmNode chooseNode(ZlmNode primary, List<ZlmNode> candidates) {
        if (primary != null) {
            return primary;
        }
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        return candidates.stream()
            .filter(java.util.Objects::nonNull)
            .filter(ZlmNode::isEnabled)
            .max(java.util.Comparator.comparingInt(ZlmNode::getWeight))
            .orElse(null);
    }

    private Long writePlaceholder(String streamId, LiveStartDTO dto, String nodeServerId, String type) {
        // 清理可能残留的同 streamId 旧行（Redis 会话已过期但 DB 行未清），避免 UNIQUE 冲突
        MediaSessionDTO old = mediaSessionManager.getByStreamId(streamId);
        if (old != null) {
            if (!mediaSessionManager.removeForNewEstablishment(old)) {
                throw new ServiceException(ServiceExceptionEnum.STREAM_NOT_READY);
            }
        }
        MediaSessionDTO placeholder = new MediaSessionDTO();
        placeholder.setCallId(streamId);
        placeholder.setStreamId(streamId);
        placeholder.setDeviceId(dto.getDeviceId());
        placeholder.setChannelId(dto.getChannelId());
        placeholder.setNodeServerId(nodeServerId);
        placeholder.setStatus(MediaSessionConstant.Status.INVITING);
        placeholder.setSessionType(type);
        placeholder.setRefCount(0);
        return mediaSessionManager.add(placeholder);
    }

    private PlayUrl fetchPlayUrls(ZlmNode node, String streamId) {
        try {
            MediaReq mediaReq = new MediaReq();
            mediaReq.setApp(ZLM_APP);
            mediaReq.setStream(streamId);
            ServerResponse<PlayUrl> resp = ZlmRestService.getPlaybackUrls(node.getHost(), node.getSecret(), mediaReq);
            if (resp != null && resp.getCode() != null && resp.getCode() == 0) {
                return embeddedZlm == null ? resp.getData() : embeddedZlm.playbackUrls(node.getServerId(), resp.getData());
            }
            log.warn("getPlaybackUrls 返回非成功, streamId={}, resp={}", streamId, resp);
        } catch (Exception e) {
            log.warn("getPlaybackUrls 异常, streamId={}: {}", streamId, e.getMessage());
        }
        return null;
    }

    /**
     * 复用前探活：按会话<b>原节点</b>（{@code info.nodeServerId}，而非重新负载均衡）向 ZLM
     * {@code isMediaOnline} 核实流是否存活。无节点信息、API 错误和查询异常返回 null，
     * 不得误当作该媒体会话消失。仅恢复请求或者选择开启复用探活时查询。
     */
    private Boolean probeExistingStream(LiveSessionInfo info, String streamId) {
        try {
            String serverId = info.getNodeServerId();
            if (serverId == null) {
                return null;
            }
            ZlmNode node = nodeService.getAvailableNode(serverId);
            if (node == null) {
                return null;
            }
            MediaReq req = new MediaReq();
            req.setApp(ZLM_APP);
            req.setStream(streamId);
            req.setSchema("rtsp");
            req.setVhost("__defaultVhost__");
            MediaOnlineStatus st = ZlmRestService.isMediaOnline(node.getHost(), node.getSecret(), req);
            return st == null || !Integer.valueOf(0).equals(st.getCode()) ? null : st.getOnline();
        } catch (Exception e) {
            log.warn("[reuse] 探活状态未知, streamId={}: {}", streamId, e.getMessage());
            return null;
        }
    }

    private static boolean hasFailedFirstStart(MediaSessionDTO row) {
        return hasRecovery(row) && MediaEstablishmentRecovery.read(row.getExtend()).attempts().stream().anyMatch(Attempt::first);
    }

    private static boolean hasRecovery(MediaSessionDTO row) {
        return row != null && MediaEstablishmentRecovery.pending(row.getExtend());
    }

    private void recoverFailedStart(String streamId, ZlmNode node, MediaProtocolHandler handler, long ownerId,
        String realCallId, Integer rtpPort, CompletableFuture<Void> future, String token, boolean acquiring,
        boolean sourceRequested, boolean inviteRequested, RegionalMediaAdmissions.Claim claim, RuntimeException failure) {
        establishment().cancelFuture(streamId, future);
        String callId = realCallId == null || realCallId.isBlank() ? null : realCallId;
        var pending = new Attempt(token, true, acquiring, callId, claim != null, rtpPort,
            sourceRequested ? Step.PENDING : Step.CONFIRMED,
            callId != null ? Step.PENDING : inviteRequested ? Step.SENT : Step.CONFIRMED);
        if (!rememberRecovery(ownerId, streamId, node.getServerId(), pending, failure)) {
            // The original row may have been replaced. Retract the exact Redis receipt only.
            if (acquiring) rollbackReference(streamId, token, redisLockUtil.fence(LOCK_PREFIX + streamId, token), failure);
            return;
        }
        try {
            String lockKey = LOCK_PREFIX + streamId;
            if (redisLockUtil.renew(lockKey, token, LOCK_HOLD_SEC)
                || Boolean.TRUE.equals(redisLockUtil.lock(lockKey, token, LOCK_HOLD_SEC))) {
                replayRecovery(streamId, ownerId, pending, token, node, handler, failure);
            }
        } catch (RegionReleaseFailure release) {
            // The previous outer finally propagated the release error independently of the media failure.
            throw release.original;
        } catch (RuntimeException error) {
            failure.addSuppressed(error);
            log.warn("直播建流补偿留待对账, streamId={}", streamId, error);
        }
    }

    private boolean rememberRecovery(long ownerId, String streamId, String nodeId, Attempt pending, RuntimeException failure) {
        try {
            for (int retry = 0; retry < 3; retry++) {
                var row = mediaSessionManager.getByStreamId(streamId);
                if (row == null || !Objects.equals(ownerId, row.getId()) || !Objects.equals(nodeId, row.getNodeServerId())) {
                    return false;
                }
                if (mediaSessionManager.rememberEstablishmentRecovery(row, pending)) return true;
            }
        } catch (RuntimeException error) {
            failure.addSuppressed(error);
        }
        log.warn("直播建流补偿写入失败, streamId={}", streamId);
        return false;
    }

    /** Existing live-session maintenance retries only durable receipts under the same stream lock. */
    public void reconcileEstablishmentRecovery(MediaSessionDTO candidate) {
        String streamId = candidate.getStreamId();
        for (Attempt pending : MediaEstablishmentRecovery.read(candidate.getExtend()).attempts()) {
            String lockKey = LOCK_PREFIX + streamId;
            String owner = redisLockUtil.generateLockValue();
            try {
                if (!Boolean.TRUE.equals(redisLockUtil.lock(lockKey, owner, LOCK_HOLD_SEC))) continue;
                try {
                    var failure = new IllegalStateException("直播补偿对账未完成");
                    replayRecovery(streamId, candidate.getId(), pending, owner, null, null, failure);
                } finally {
                    redisLockUtil.unLock(lockKey, owner);
                }
            } catch (RuntimeException error) {
                log.warn("直播补偿对账失败, streamId={}", streamId, error);
            }
        }
    }

    private void replayRecovery(String streamId, long ownerId, Attempt attempt, String lockOwner, ZlmNode node,
        MediaProtocolHandler handler, RuntimeException failure) {
        MediaSessionDTO row = recoveryOwner(streamId, ownerId, attempt);
        if (row == null) return;
        if (attempt.rollbackPending()) {
            Boolean owns = rollbackReference(streamId, attempt.token(),
                redisLockUtil.fence(LOCK_PREFIX + streamId, lockOwner), failure);
            if (owns == null) return;
            if (!attempt.first() || !owns) {
                mediaSessionManager.updateEstablishmentRecovery(row, attempt, null, false);
                return;
            }
            var rolledBack = attempt.rolledBack();
            if (!mediaSessionManager.updateEstablishmentRecovery(row, attempt, rolledBack, false)) return;
            attempt = rolledBack;
            row = recoveryOwner(streamId, ownerId, attempt);
            if (row == null) return;
        }
        if (!attempt.first()) return;
        LiveSessionInfo cached = liveStreamRegistry.getSession(streamId);
        if (cached != null && isActive(cached.getStatus())) return;
        if (attempt.rtp() != Step.CONFIRMED || attempt.sip() != Step.CONFIRMED) {
            if (handler == null) handler = mediaProtocolRouter.resolveForDevice(row.getDeviceId());
            if (!(handler instanceof EstablishmentRecovery recoverable)) return;
            if (node == null) {
                node = nodeService.getAvailableNode(row.getNodeServerId());
                if (node == null && regional != null) node = regional.registeredNode(row.getNodeServerId());
            }
            advanceProtocolRecovery(row, attempt, recoverable, node);
            row = mediaSessionManager.getByStreamId(streamId);
            if (row == null || !Objects.equals(ownerId, row.getId())) return;
            final String token = attempt.token();
            attempt = MediaEstablishmentRecovery.read(row.getExtend()).attempts().stream()
                .filter(item -> token.equals(item.token())).findFirst().orElse(null);
            if (attempt == null) return;
        }
        if (attempt.rtp() != Step.CONFIRMED || attempt.sip() != Step.CONFIRMED) return;
        if (attempt.reserved()) {
            if (regional == null) return;
            try {
                regional.releaseEstablishment(streamId, row.getId(), row.getExtend());
            } catch (RuntimeException release) {
                // Keep the receipt for the next maintenance pass, including when both transports have closed.
                throw new RegionReleaseFailure(release);
            }
        }
        mediaSessionManager.updateEstablishmentRecovery(row, attempt, null, true);
    }

    private static final class RegionReleaseFailure extends RuntimeException {
        private final RuntimeException original;

        RegionReleaseFailure(RuntimeException cause) {
            super(cause);
            original = cause;
        }
    }

    private MediaSessionDTO recoveryOwner(String streamId, long ownerId, Attempt attempt) {
        var row = mediaSessionManager.getByStreamId(streamId);
        return row != null && Objects.equals(ownerId, row.getId())
            && MediaEstablishmentRecovery.read(row.getExtend()).attempts().contains(attempt) ? row : null;
    }

    private void advanceProtocolRecovery(MediaSessionDTO row, Attempt attempt, EstablishmentRecovery handler, ZlmNode node) {
        if (attempt.rtp() == Step.PENDING && node != null) {
            var sending = attempt.withRtp(Step.SENT);
            if (!mediaSessionManager.updateEstablishmentRecovery(row, attempt, sending, false)) return;
            RtpClose outcome = handler.closeEstablishmentRtp(MediaTerminateContext.builder()
                .node(node).streamId(row.getStreamId()).reason("establish_failed").build(), attempt.rtpPort());
            row = mediaSessionManager.getByStreamId(row.getStreamId());
            if (row == null) return;
            final String token = sending.token();
            var current = MediaEstablishmentRecovery.read(row.getExtend()).attempts().stream()
                .filter(item -> token.equals(item.token()) && item.rtp() == Step.SENT)
                .findFirst().orElse(null);
            if (current == null) return;
            attempt = current.withRtp(switch (outcome) {
                case CONFIRMED -> Step.CONFIRMED;
                case REJECTED -> Step.PENDING;
                case UNKNOWN -> Step.SENT;
            });
            if (!mediaSessionManager.updateEstablishmentRecovery(row, current, attempt, false)) return;
            row = recoveryOwner(row.getStreamId(), row.getId(), attempt);
            if (row == null) return;
        }
        if (attempt.sip() != Step.PENDING) return;
        if (Objects.equals(attempt.callId(), row.getCallId())
            && Objects.equals(row.getStatus(), MediaSessionConstant.Status.FAILED)) {
            mediaSessionManager.updateEstablishmentRecovery(row, attempt, attempt.withSip(Step.CONFIRMED), false);
            return;
        }
        if (handler.canEndEstablishmentDialog(attempt.callId())
            && mediaSessionManager.updateEstablishmentRecovery(row, attempt, attempt.withSip(Step.SENT), false)) {
            handler.endEstablishmentDialog(attempt.callId());
        }
    }

    private boolean isEstablishing(MediaSessionDTO row, Long placeholderId, ZlmNode node) {
        return ownsPlaceholder(row, placeholderId, node)
            && (isActive(row.getStatus()) || Objects.equals(MediaSessionConstant.Status.INVITING, row.getStatus()));
    }

    private boolean ownsPlaceholder(MediaSessionDTO row, Long placeholderId, ZlmNode node) {
        return row != null && Objects.equals(placeholderId, row.getId())
            && Objects.equals(node.getServerId(), row.getNodeServerId());
    }

    private LivePlayDTO buildDTO(String streamId, LiveSessionInfo info) {
        return buildDTO(streamId, info, liveStreamRegistry.getRef(streamId));
    }

    private LivePlayDTO buildDTO(String streamId, LiveSessionInfo info, long ref) {
        LivePlayDTO dto = new LivePlayDTO();
        dto.setStreamId(streamId);
        dto.setCallId(info.getCallId());
        dto.setStatus(info.getStatus());
        dto.setRefCount(ref);
        if (info.getPlayUrlsJson() != null) {
            try {
                dto.setPlayUrls(JSON.parseObject(info.getPlayUrlsJson(), PlayUrl.class));
            } catch (Exception ignored) {
            }
        }
        return dto;
    }
}
