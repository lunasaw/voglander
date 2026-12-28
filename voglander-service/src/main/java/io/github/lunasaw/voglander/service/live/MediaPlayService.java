package io.github.lunasaw.voglander.service.live;

import java.util.List;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeLiveSource;

import io.github.lunasaw.voglander.manager.domaon.dto.MediaSessionDTO;
import io.github.lunasaw.voglander.service.live.dto.LivePlayDTO;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;

/**
 * 媒体播放编排服务（直播）。
 * <p>
 * 负责选节点 → openRtpServer → 预写 INVITING 占位会话 → 发 INVITE → 等流就绪 → 拼 PlayUrls →
 * 引用计数与会话注册。单 INVITE 多路复用：同一 streamId 的多观看者共享一路拉流。
 * 回放方法（startPlayback/stopPlayback/controlPlayback）在 Sprint 2 扩展。
 * </p>
 *
 * @author luna
 */
public interface MediaPlayService {
    io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeLiveSource.Stream
        startRegionalGbCascade(LiveStartDTO dto, String playbackStart, String playbackEnd);
    io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeLiveSource.Stream
        startGbCascadeLive(LiveStartDTO dto);
    io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeLiveSource.Stream
        startGbCascadeArchive(LiveStartDTO dto, String playbackStart, String playbackEnd);
    CascadeLiveSource.Stream startGbCascadeArchive(LiveStartDTO dto, String playbackStart, String playbackEnd,
        CascadeLiveSource.ArchiveOptions options);



    /**
     * 开始直播（首播 / 复用）。幂等：同通道多次调用复用同一路拉流并累加引用计数。
     *
     * @param dto 直播请求
     * @return 播放信息（streamId / callId / status / playUrls / refCount）
     */
    LivePlayDTO startLive(LiveStartDTO dto);

    LivePlayDTO startPlayback(LiveStartDTO dto, String startTime, String endTime);

    String negotiateWebRtc(String streamId, String sdp);

    /**
     * 停止直播（引用计数 -1；归零后延迟回收）。
     *
     * @param streamId 流标识
     * @return 是否成功受理
     */
    boolean stopLive(String streamId);

    /**
     * 仅供空闲回收使用。与建流、复用和释放互斥，确认待回收标记仍在且无引用后才关流。
     * 锁被占用时保留标记，交给后续扫描。
     */
    void closeIfIdle(String streamId);

    /** 对账探活开始时的会话身份。同名流可以在同一节点多次建立。 */
    record ProbeTarget(String streamId, Long sessionId, String serverId, String callId) {}

    /** 仅供周期对账使用。探活明确离线后，在建流和关流锁内确认仍是原 ACTIVE 会话才收尾。 */
    void closeAfterOfflineProbe(ProbeTarget target);

    /**
     * 节点退出时仅清理枚举到的原会话。节点已不可用，沿用本地收尾语义，不发 BYE。
     */
    void closeOnNodeExit(MediaSessionDTO snapshot);

    /**
     * 查询直播状态（轮询兜底）。
     *
     * @param streamId 流标识
     * @return 播放信息，不存在抛 {@code LIVE_STREAM_NOT_FOUND}
     */
    LivePlayDTO getLive(String streamId);

    /** 查询活跃直播，未指定设备时返回全部设备的直播。 */
    List<LivePlayDTO> listActiveLiveSessions(String deviceId);

    /**
     * 心跳续约（防误回收）。
     *
     * @param streamId 流标识
     */
    void keepAlive(String streamId);

    /**
     * 真实关流（GC 空闲回收终态）。复用节点解析能力：
     * {@code getByStreamId → nodeServerId → ZlmNode}，执行 {@code closeRtpServer} + {@code sendBye}，
     * 标会话 CLOSED，发 SSE {@code live.closed}，清 Registry 与 pending_close 标记。
     * <p>
     * 幂等：会话不存在或下游失败均尽力收尾（清 Registry/删 key），不抛异常阻断 GC。
     *
     * @param streamId 流标识
     */
    void closeStream(String streamId);

    /**
     * 真实关流（带来源 reason）。收尾动作同 {@link #closeStream(String)}，
     * 但 SSE {@code live.closed} 的 {@code reason} 取传入值，便于前端与排障区分来源
     * （{@code stream_offline} / {@code none_reader} / {@code idle_gc} / {@code node_exited}）。
     * <p>
     * 含**标准对话内 BYE**（{@code sendBye(callId)}）——平台作为 UAC 主动结束会话，
     * 符合 SIP/GB28181：established 对话由一方发 BYE 终止，而非单方面删缓存。
     *
     * @param streamId 流标识
     * @param reason   下线来源（透传到 SSE {@code reason}），null 视为 {@code idle_gc}
     */
    void closeStream(String streamId, String reason);

    /**
     * 处理媒体节点的流下线回调。与同名流建流互斥，仅收尾归属于来源节点的会话。
     * 等待建流锁前记录会话身份，取锁后只收尾同一会话。旧事件未携带 serverId 时不限制来源节点。
     * 事件本身没有 Call-ID，无法追溯首次处理前已经发生的同节点换流。
     */
    void closeStreamFromNode(String streamId, String serverId, String reason);
}
