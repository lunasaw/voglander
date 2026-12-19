package io.github.lunasaw.voglander.web.api.onvif;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import io.github.lunasaw.voglander.manager.service.AlarmService;
import io.github.lunasaw.voglander.repository.entity.AlarmDO;

/** 只模拟事务和持久化。持锁前不串行事务，故遗漏登记锁会直接在查重处失败。 */
final class OnvifAlarmStore extends AbstractPlatformTransactionManager {
    private final ReentrantLock registration = new ReentrantLock();
    private final ThreadLocal<List<AlarmDO>> staged = new ThreadLocal<>();
    final List<AlarmDO> committed = new CopyOnWriteArrayList<>();
    final List<String> order = new CopyOnWriteArrayList<>();
    CountDownLatch contenders;
    boolean failCommit;

    OnvifAlarmStore(AlarmService rows) {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "onvif"), AlarmDO.class);
        when(rows.count(any())).thenAnswer(i -> {
            assertTrue(registration.isHeldByCurrentThread());
            var params = parameters(i.getArgument(0), "device_id", "extend");
            return committed.stream().filter(a -> params.contains(a.getDeviceId()) && params.contains(a.getExtend())).count();
        });
        when(rows.save(any())).thenAnswer(i -> {
            assertTrue(registration.isHeldByCurrentThread());
            var alarm = i.<AlarmDO>getArgument(0);
            alarm.setId(478001L + committed.size() + staged.get().size());
            staged.get().add(alarm);
            order.add("save");
            return true;
        });
        when(rows.getById(any())).thenAnswer(i -> committed.stream()
            .filter(a -> a.getId().equals(i.getArgument(0))).findFirst().orElse(null));
        when(rows.page(any(Page.class), any())).thenAnswer(i -> {
            Page<AlarmDO> page = i.getArgument(0);
            LambdaQueryWrapper<AlarmDO> query = i.getArgument(1);
            var params = parameters(query, "device_id", "ORDER BY alarm_time DESC");
            boolean filterType = query.getSqlSegment().contains("alarm_type");
            var results = committed.stream().filter(a -> params.contains(a.getDeviceId()))
                .filter(a -> !filterType || params.contains(a.getAlarmType()))
                .sorted(Comparator.comparing(AlarmDO::getAlarmTime).reversed()).toList();
            return page.setTotal(results.size()).setRecords(results);
        });
    }

    private static Collection<Object> parameters(LambdaQueryWrapper<AlarmDO> query, String... clauses) {
        for (String clause : clauses) assertTrue(query.getSqlSegment().contains(clause), query.getSqlSegment());
        return query.getParamNameValuePairs().values();
    }

    void lock() throws InterruptedException {
        assertNotNull(staged.get());
        if (contenders != null) {
            contenders.countDown();
            assertTrue(contenders.await(5, TimeUnit.SECONDS));
        }
        assertTrue(registration.tryLock(5, TimeUnit.SECONDS));
    }

    @Override protected Object doGetTransaction() { return new Object(); }
    @Override protected void doBegin(Object tx, TransactionDefinition definition) { staged.set(new ArrayList<>()); }

    @Override protected void doCommit(DefaultTransactionStatus status) {
        if (failCommit) throw new IllegalStateException("commit failed");
        committed.addAll(staged.get());
        order.add("commit");
    }

    @Override protected void doRollback(DefaultTransactionStatus status) { order.add("rollback"); }

    @Override protected void doCleanupAfterCompletion(Object tx) {
        staged.remove();
        if (registration.isHeldByCurrentThread()) registration.unlock();
    }
}
