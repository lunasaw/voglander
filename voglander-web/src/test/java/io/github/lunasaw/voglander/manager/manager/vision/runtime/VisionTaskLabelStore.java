package io.github.lunasaw.voglander.manager.manager.vision.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTaskLabelMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTemplateMapper;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** A transaction stages changes only after the real service requests the template writer lock. */
final class VisionTaskLabelStore extends AbstractPlatformTransactionManager implements VisionTaskLabelMapper {
    record Labels(String group, int version, List<String> tags) { }
    private static final Labels EMPTY = new Labels("", 0, List.of());
    private final ReentrantLock writer = new ReentrantLock();
    private final ThreadLocal<Map<String, Labels>> staged = new ThreadLocal<>();
    private volatile Map<String, Labels> committed = Map.of();
    private final List<JSONObject> tasks;
    final String first;
    final String second;
    CountDownLatch contenders;
    boolean stopped;
    boolean accepted;
    boolean failTags;
    boolean failRead;
    boolean revoked;

    VisionTaskLabelStore(JSONObject newer, JSONObject older) {
        tasks = List.of(newer, older);
        first = older.getString("taskId");
        second = newer.getString("taskId");
    }

    void seedVersion(String taskId, int version) {
        committed = Map.of(taskId, new Labels("", version, List.of()));
    }

    int lockTemplate() throws InterruptedException {
        assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
        assertFalse(TransactionSynchronizationManager.isCurrentTransactionReadOnly());
        if (contenders != null) {
            contenders.countDown();
            assertTrue(contenders.await(5, TimeUnit.SECONDS));
        }
        assertTrue(writer.tryLock(5, TimeUnit.SECONDS));
        staged.set(new HashMap<>(committed));
        return 1;
    }

    @Override protected Object doGetTransaction() { return new Object(); }
    @Override protected void doBegin(Object tx, TransactionDefinition definition) { }
    @Override protected void doCommit(DefaultTransactionStatus status) {
        if (staged.get() != null) committed = Map.copyOf(staged.get());
    }
    @Override protected void doRollback(DefaultTransactionStatus status) { }
    @Override protected void doCleanupAfterCompletion(Object tx) {
        staged.remove();
        if (writer.isHeldByCurrentThread()) writer.unlock();
    }

    @Override
    public int insertFirst(String taskId, String group) {
        return staged.get().putIfAbsent(taskId, new Labels(group, 1, List.of())) == null ? 1 : 0;
    }

    @Override
    public int replaceGroup(String taskId, int expected, String group) {
        var current = staged.get().get(taskId);
        if (current == null || current.version() != expected) return 0;
        staged.get().put(taskId, new Labels(group, expected + 1, current.tags()));
        return 1;
    }

    @Override
    public int deleteTags(String taskId) {
        var current = staged.get().get(taskId);
        staged.get().put(taskId, new Labels(current.group(), current.version(), List.of()));
        return current.tags().size();
    }

    @Override
    public int insertTags(String taskId, List<String> tags) {
        var current = staged.get().get(taskId);
        assertTrue(current.tags().isEmpty());
        var inserted = failTags ? tags.subList(0, tags.size() - 1) : tags;
        staged.get().put(taskId, new Labels(current.group(), current.version(), List.copyOf(inserted)));
        return inserted.size();
    }

    private boolean canReview(long actor, String id) {
        return actor == 1 || ((actor == 32 || (actor == 31 && !revoked)) && id.equals(first));
    }

    private boolean canUse(long actor) {
        return actor == 1 || (!revoked && actor == 31);
    }

    private Stream<JSONObject> select(long actor, String owner, int use, Filter filter) {
        if (failRead) throw new IllegalStateException("read failed");
        return tasks.stream().filter(task -> {
            var id = task.getString("taskId");
            var labels = committed.getOrDefault(id, EMPTY);
            return (canReview(actor, id) || (use == 1 && canUse(actor) && "31".equals(owner)))
                && (filter.taskId() == null || id.equals(filter.taskId()))
                && (filter.releaseId() == null || filter.releaseId().equals(task.getString("releaseId")))
                && (filter.groupName() == null || labels.group().equals(filter.groupName()))
                && (filter.tag() == null || labels.tags().contains(filter.tag()));
        });
    }

    @Override
    public long count(long actor, String owner, int use, Filter filter) {
        return select(actor, owner, use, filter).count();
    }

    @Override
    public List<Row> page(long actor, String owner, int use, Filter filter, long offset, int limit) {
        return select(actor, owner, use, filter).skip(offset).limit(limit).flatMap(task -> {
            var id = task.getString("taskId");
            var labels = committed.getOrDefault(id, EMPTY);
            var time = Instant.ofEpochMilli(task.getLongValue("lastAnalysisTime"));
            Stream<String> tags = labels.tags().isEmpty() ? Stream.of((String) null) : labels.tags().stream();
            return tags.map(tag -> new Row(id, "31", task.getString("releaseId"),
                task.getString("deviceId"), task.getString("channelId"), task.getString("deviceName"),
                task.getString("channelName"), stopped ? "CANCELLED" : "RUNNING", accepted ? "PENDING" : "RUNNING",
                task.getString("health"), canUse(actor), canReview(actor, id),
                accepted ? null : LocalDateTime.ofInstant(time, ZoneOffset.UTC),
                accepted ? null : task.getString("hasPerson"), VisionTemplateMapper.OFFICIAL,
                JSONObject.of("displayName", task.getString("templateName")).toJSONString(), 1,
                labels.group(), labels.version(), tag));
        }).toList();
    }
}
