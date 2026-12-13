package io.github.lunasaw.voglander.common.event;

/**
 * ZLM 流上线事件。
 * <p>
 * 由 {@code VoglanderZlmHookServiceImpl.onStreamChanged} 发布（integration 层），
 * 由 {@code LiveStreamEventListener} 消费（service 层，完成首播 future + 推 SSE live.ready）。
 * 置于 voglander-common 以打破 service→integration 的循环依赖。
 * </p>
 *
 * @author luna
 */
public class StreamReadyEvent {

    /**
     * 流标识（ZLM stream id，即 streamId）。
     */
    private final String streamId;

    private final String serverId;
    private final String app;

    /** 保留只关心流名的内部事件。缺少来源时不能确认首播。 */
    public StreamReadyEvent(String streamId) {
        this(streamId, null, null);
    }

    public StreamReadyEvent(String streamId, String serverId, String app) {
        this.streamId = streamId;
        this.serverId = serverId;
        this.app = app;
    }

    public String getServerId() {
        return serverId;
    }

    public String getApp() {
        return app;
    }

    public String getStreamId() {
        return streamId;
    }
}
