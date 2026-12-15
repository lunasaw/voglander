package io.github.lunasaw.voglander.service.image;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.voglander.manager.manager.ImageCollectionRegionBindingManager;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionBindingStore;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionDispatchStore;
import io.github.lunasaw.voglander.repository.image.ImageCollectionRegionRuleStore;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImageCollectionRegionDispatchTest {
    @TempDir Path dir;

    private static final String VERSION = "offline-seed-v1";
    private static final String REGION = "500000";
    private static final String CHILD = "500103";
    private static final String FOREIGN = "110105";
    private static final String DEVICE = "local-camera-a";
    private static final String CHANNEL = "local-channel";
    private static final long SLOT_START = 1_800_000_000_000L;

    @Test
    void firstMatchingOnlineCameraStartsInCurrentSlotAndRestartDoesNotReplay(@TempDir Path dir) {
        Fixture fixture = new Fixture(dir);
        var rule = fixture.createRule();
        assertEquals(ImageCollectionRegionRuleService.ExecutionState.WAITING_FOR_DEVICES, rule.executionState());
        fixture.scheduler.poll();
        assertEquals(0, fixture.submissions());
        fixture.addCamera(DEVICE, 1, 0);
        fixture.addCamera("different-region", 1, 1);
        fixture.addCamera("unassigned", 1, 1);
        fixture.bind(CHILD);
        fixture.scheduler.poll();
        assertEquals(0, fixture.submissions());
        fixture.db.update("UPDATE tb_device_channel SET status=1 WHERE device_id=?", DEVICE);
        fixture.now.incrementAndGet();
        fixture.scheduler.poll();
        fixture.scheduler.poll();
        assertEquals(1, fixture.submissions());
        assertEquals(ImageCollectionRegionRuleService.ExecutionState.ELIGIBLE, fixture.service.detail(1, rule.ruleId()).executionState());
        fixture.policy.requireChild("child-1", rule.ruleId(), DEVICE, CHANNEL, fixture.now.get());
        var restored = new Fixture(dir);
        restored.scheduler.poll();
        assertEquals(1, restored.submissions());
        restored.now.addAndGet(180_000);
        restored.scheduler.poll();
        assertEquals(2, restored.submissions()); // Only current slot, never the two missed slots.
        assertEquals(2, new HashSet<>(restored.db.queryForList("SELECT child_key FROM capture_fixture", String.class)).size());
        assertThrows(ServiceException.class, () -> restored.policy.requireChild("child-1", rule.ruleId(), DEVICE, CHANNEL, restored.now.get()));
    }

    @Test
    void disableRevocationRebindingAndOfflineAllFailBeforeLeasing() {
        Fixture f = new Fixture(dir);
        var rule = f.createRule();
        f.addCamera(DEVICE, 1, 1);
        f.addCamera("different-region", 1, 1);
        f.bind(CHILD);
        f.scheduler.poll();
        f.policy.requireChild("child-1", rule.ruleId(), DEVICE, CHANNEL, f.now.get());

        f.db.update("UPDATE tb_device SET status=0 WHERE device_id=?", DEVICE);
        assertThrows(ServiceException.class, () -> f.policy.requireChild("child-1", rule.ruleId(), DEVICE, CHANNEL, f.now.get()));
        f.db.update("UPDATE tb_device SET status=1 WHERE device_id=?", DEVICE);
        f.bind(FOREIGN);
        assertThrows(ServiceException.class, () -> f.policy.requireChild("child-1", rule.ruleId(), DEVICE, CHANNEL, f.now.get()));
        f.bind(CHILD);
        f.db.update("UPDATE tb_user SET status=0 WHERE id=1");
        assertThrows(ServiceException.class, () -> f.policy.requireChild("child-1", rule.ruleId(), DEVICE, CHANNEL, f.now.get()));
        f.now.addAndGet(60_000);
        f.scheduler.poll();
        assertEquals(1, f.submissions());

        f.db.update("UPDATE tb_user SET status=1 WHERE id=1");
        f.scheduler.poll();
        assertEquals(2, f.submissions());
        f.policy.requireChild("child-2", rule.ruleId(), DEVICE, CHANNEL, f.now.get());
        f.db.update("UPDATE tb_menu SET status=0 WHERE permission='Image:Collection:Create'");
        assertThrows(ServiceException.class, () -> f.policy.requireChild("child-2", rule.ruleId(), DEVICE, CHANNEL, f.now.get()));
        f.db.update("UPDATE tb_menu SET status=1 WHERE permission='Image:Collection:Create'");
        f.service.disable(1, rule.ruleId());
        assertThrows(ServiceException.class, () -> f.policy.requireChild("child-2", rule.ruleId(), DEVICE, CHANNEL, f.now.get()));
        f.now.addAndGet(60_000);
        f.scheduler.poll();
        assertEquals(2, f.submissions());
    }

    @Test
    void transactionRollsBackLinkAndJobThenAllowsRetry(@TempDir Path dir) {
        Fixture f = new Fixture(dir);
        f.createRule();
        f.addCamera(DEVICE, 1, 1);
        f.addCamera("different-region", 1, 1);
        f.bind(CHILD);
        f.failAfterChildWrite = true;
        f.scheduler.poll();
        assertEquals(0, f.submissions());
        assertEquals(0, f.db.queryForObject("SELECT COUNT(*) FROM tb_image_collection_region_dispatch", Integer.class));
        f.failAfterChildWrite = false;
        f.scheduler.poll();
        assertEquals(1, f.submissions());
    }

    @Test
    void disabledFeatureDoesNotDispatchOrClaimAnExistingChild(@TempDir Path dir) {
        Fixture live = new Fixture(dir);
        var rule = live.createRule();
        live.addCamera(DEVICE, 1, 1);
        live.addCamera("different-region", 1, 1);
        live.bind(CHILD);
        live.scheduler.poll();
        assertEquals(1, live.submissions());
        Fixture disabled = new Fixture(dir, false);
        disabled.now.addAndGet(60_000);
        disabled.scheduler.poll();
        assertEquals(1, disabled.submissions());
        assertEquals(ImageCollectionRegionRuleService.ExecutionState.SCHEDULER_DISABLED,
            disabled.service.detail(1, rule.ruleId()).executionState());
        assertThrows(ServiceException.class,
            () -> disabled.policy.requireChild("child-1", rule.ruleId(), DEVICE, CHANNEL, live.now.get()));
    }

    private static final class Fixture {
        final String catalogIdentity;
        final AtomicLong now = new AtomicLong(SLOT_START + 1000);
        final JdbcTemplate db;
        final ImageCollectionRegionExecutionPolicy policy;
        final ImageCollectionRegionRuleScheduler scheduler;
        final ImageCollectionRegionRuleService service;
        boolean failAfterChildWrite;

        Fixture(Path dir) {
            this(dir, true);
        }

        Fixture(Path dir, boolean enabled) {
            var source = new DriverManagerDataSource("jdbc:sqlite:" + dir.resolve("dispatch.db"));
            var schema = new SqliteSchemaInitializer();
            ReflectionTestUtils.setField(schema, "dataSource", source);
            schema.initSchemaIfEmpty();
            db = new JdbcTemplate(source);
            db.execute("CREATE TABLE IF NOT EXISTS capture_fixture (child_key VARCHAR(128) UNIQUE, task_id VARCHAR(64))");
            var catalog = new TianyanRegionCatalog(false, "", "", "", true);
            catalogIdentity = catalog.bindingIdentity();
            var regions = new ImageCollectionRegionService(catalog, null, null,
                new ImageCollectionRegionBindingManager(new ImageCollectionRegionBindingStore(db)), "", "");
            var store = new ImageCollectionRegionDispatchStore(db);
            var rules = new ImageCollectionRegionRuleStore(db);
            policy = new ImageCollectionRegionExecutionPolicy(store, rules, regions, enabled);
            service = new ImageCollectionRegionRuleService(rules, catalog, policy, store);
            var child = new ImageCollectionRegionChildDispatch(new DataSourceTransactionManager(source), store, policy, (request, rule) -> {
                assertEquals(DEVICE, request.deviceId());
                assertEquals(CHANNEL, request.channelId());
                assertEquals(REGION, request.regionCode());
                String taskId = "child-" + (submissions() + 1);
                db.update("INSERT INTO capture_fixture (child_key,task_id) VALUES (?,?)", request.idempotencyKey(), taskId);
                if (failAfterChildWrite) throw new IllegalStateException("fixture transactional failure");
                return taskId;
            }, now::get);
            scheduler = new ImageCollectionRegionRuleScheduler(policy, rules, store, regions, child, now::get);
        }

        ImageCollectionRegionRuleService.RuleDTO createRule() {
            assertTrue(service.capabilities(1L).schedulerEnabled());
            return service.create(1, "create-region", new ImageCollectionRegionRuleService.CreateCommand("未来区域采集", REGION, VERSION, 60));
        }

        int submissions() {
            return db.queryForObject("SELECT COUNT(*) FROM capture_fixture", Integer.class);
        }

        void addCamera(String device, int deviceStatus, int channelStatus) {
            db.update("INSERT INTO tb_device (device_id,status,ip,port,server_ip) VALUES (?,?,'127.0.0.1',5060,'127.0.0.1')", device, deviceStatus);
            db.update("INSERT INTO tb_device_channel (channel_id,device_id,status) VALUES (?,?,?)", CHANNEL, device, channelStatus);
        }

        void bind(String code) {
            var bindings = List.of(new ImageCollectionRegionService.Binding(DEVICE, CHANNEL, code),
                new ImageCollectionRegionService.Binding("different-region", CHANNEL, FOREIGN));
            db.update("""
                UPDATE tb_image_collection_region_setting SET revision=revision+1,region_version=?,contents=? WHERE id=1
                """, "@identity-v1", JSON.toJSONString(java.util.Map.of("identity", catalogIdentity, "bindings", bindings)));
        }
    }
}
