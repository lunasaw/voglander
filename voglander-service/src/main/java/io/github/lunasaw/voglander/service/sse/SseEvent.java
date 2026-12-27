package io.github.lunasaw.voglander.service.sse;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * SSE 实时事件值对象。
 * <p>
 * {@code topic} 用于 emitter 订阅匹配与 SSE {@code event:} 字段（如 {@code live.ready}、{@code device.online}）；
 * {@code data} 为事件体，下发前整体 FastJSON2 序列化。
 * {@code originId} 标记发布节点（回路抑制用，见 {@link RedisBackedSseEventBus}）。
 * </p>
 *
 * @author luna
 */
@Data
@NoArgsConstructor
public class SseEvent {

    /**
     * 事件主题，如 "live.ready" / "device.online" / "alarm.new"。
     */
    private String topic;

    /**
     * 事件体，序列化为 JSON 下发。
     */
    private Object data;

    /**
     * 发布节点标识（origin 回路抑制）：{@code publish} 时由本节点 {@code nodeId} 填充，
     * Redis 监听器收到 {@code originId == nodeId} 的回路广播时跳过本地分发（本节点已直发）。
     * 异节点 {@code originId} 不同，照常分发。
     */
    private String originId;

    /**
     * 可选 SSE {@code id:} 字段（仅 {@code event.created}/{@code event.updated} 设置为 {@code <eventId>:<revision>}；
     * 既有主题保持 {@code null}，下发时省略 {@code id:} 行以守住 API-01）。
     */
    private String id;

    /**
     * 设备感知事件内部资源授权目标（用于每帧投递前的历史登记 ACL 核验与跨节点透传，绝不写入线协议 {@code data:}）。
     */
    private EventAuthTarget authTarget;

    /**
     * 业务构造：仅 topic + data，originId 由 {@code publish} 阶段回填。保持既有调用方兼容。
     *
     * @param topic 事件主题
     * @param data 事件体
     */
    public SseEvent(String topic, Object data) {
        this.topic = topic;
        this.data = data;
    }

    /**
     * 兼容构造：topic + data + originId。
     */
    public SseEvent(String topic, Object data, String originId) {
        this.topic = topic;
        this.data = data;
        this.originId = originId;
    }

    /**
     * 设备感知事件构造：显式携带 SSE {@code id:} 与内部授权目标。
     */
    public SseEvent(String topic, String id, Object data, EventAuthTarget authTarget) {
        this.topic = topic;
        this.id = id;
        this.data = data;
        this.authTarget = authTarget;
    }

    /**
     * 内部资源授权目标快照（随 Redis Pub/Sub 信封透传，不进入客户端可见的 {@code data:} JSON）。
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class EventAuthTarget {
        private String sourceId;
        private String siteId;
        private String registrationId;
        private String channelRegistrationId;
    }
}
