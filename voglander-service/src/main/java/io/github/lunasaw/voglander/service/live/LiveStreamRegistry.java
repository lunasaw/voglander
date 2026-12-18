package io.github.lunasaw.voglander.service.live;

import java.util.concurrent.CompletableFuture;

import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil.Fence;

/**
 * 直播流注册中心。
 * <p>
 * 以 {@code streamId} 为键，管理直播/回放会话的引用计数、会话快照、首播就绪 future 与 TTL 续约。
 * 引用计数与会话快照外置 Redis（集群共享），首播就绪 future 为节点本地协调（跨节点由 Pub/Sub 唤醒）。
 * </p>
 *
 * @author luna
 */
public interface LiveStreamRegistry {

    /** A callback can signal a wait. A verified protocol confirms readiness against its media source. */
    final class ReadyFuture extends CompletableFuture<Void> {
        private final boolean sourceVerificationRequired;
        private final CompletableFuture<Void> hookSignal = new CompletableFuture<>();
        private volatile boolean fromHook;

        public ReadyFuture() {
            this(true);
        }

        public ReadyFuture(boolean sourceVerificationRequired) {
            this.sourceVerificationRequired = sourceVerificationRequired;
        }

        boolean requiresSourceVerification() {
            return sourceVerificationRequired;
        }

        boolean signalHook() {
            return !isDone() && hookSignal.complete(null);
        }

        public CompletableFuture<Object> mediaSignal() {
            return CompletableFuture.anyOf(this, hookSignal);
        }

        public boolean confirmFromHook() {
            if (isDone()) {
                return false;
            }
            fromHook = true;
            return complete(null);
        }

        public boolean isFromHook() {
            return fromHook;
        }
    }

    record Snapshot(LiveSessionInfo info, String encoded) {}

    /** 首播编排需要原子确认及按调用回退。普通读取和回收仍使用原注册中心接口。 */
    interface Establishment extends LiveStreamRegistry {
        Snapshot getSnapshot(String streamId);

        /** Confirm the session and its reference and TTLs together under the stream lease. */
        long acquire(String streamId, Snapshot previous, LiveSessionInfo first, String attempt, Fence fence, long ttlSeconds);

        /** Undo the contribution of this attempt if Redis applied it before returning an error. */
        boolean rollbackAcquire(String streamId, String attempt, Fence fence, int pendingCloseSeconds);

        void forgetAcquire(String streamId, String attempt);

        /** Remove only the specified wait, even if the stream name has already been reused. */
        void cancelFuture(String streamId, CompletableFuture<Void> future);
    }

    /**
     * 增加引用计数，返回新值。
     *
     * @param streamId 流标识
     * @return 自增后的引用计数
     */
    long incRef(String streamId);

    /**
     * 减少引用计数，返回新值（不低于 0）。
     *
     * @param streamId 流标识
     * @return 自减后的引用计数（>=0）
     */
    long decRef(String streamId);

    /**
     * 读取引用计数。
     *
     * @param streamId 流标识
     * @return 当前引用计数（无记录返回 0）
     */
    long getRef(String streamId);

    /**
     * 存储会话信息（默认 TTL）。
     *
     * @param streamId 流标识
     * @param info 会话信息
     */
    void putSession(String streamId, LiveSessionInfo info);

    /**
     * 读取会话信息。
     *
     * @param streamId 流标识
     * @return 会话信息，无则 null
     */
    LiveSessionInfo getSession(String streamId);

    /**
     * 删除会话（流关闭时清理 session + refcount + 本地 future）。
     *
     * @param streamId 流标识
     */
    void remove(String streamId);

    /**
     * 注册首播等待 future（流就绪前阻塞）。
     *
     * @param streamId 流标识
     * @param future 等待 future
     */
    default void registerFuture(String streamId, CompletableFuture<Void> future) {
        registerFuture(streamId, null, null, future);
    }

    /** 在建流前绑定所选媒体节点和收流应用。 */
    void registerFuture(String streamId, String serverId, String app, CompletableFuture<Void> future);

    /** 仅供内部直接唤醒。媒体回调须经 {@link #completeFromHook} 核对来源。 */
    void completeFuture(String streamId);

    /** 仅当回调匹配并首次通知当前等待者时返回 true。 */
    boolean completeFromHook(String streamId, String serverId, String app);

    /**
     * 续约 session/refcount 的 TTL。
     *
     * @param streamId 流标识
     * @param ttlSeconds TTL 秒数
     */
    void keepAlive(String streamId, long ttlSeconds);
}
