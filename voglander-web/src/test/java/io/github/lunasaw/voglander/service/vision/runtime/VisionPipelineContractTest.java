package io.github.lunasaw.voglander.service.vision.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import io.github.lunasaw.voglander.client.domain.image.SnapshotContent;
import io.github.lunasaw.voglander.client.domain.vision.VisionStateMutationResult;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport;
import io.github.lunasaw.voglander.common.event.BusinessTaskSseEvent;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager;
import io.github.lunasaw.voglander.service.image.CaptureStreamLease;
import io.github.lunasaw.voglander.service.sse.BusinessTaskSseEventListener;
import io.github.lunasaw.voglander.service.sse.SseEventBus;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class VisionPipelineContractTest extends VisionPipelineContractSupport {
    @Test
    void administratorPublishesWithUseAndReview() throws Exception {
        expect(get(TEMPLATES), 0, "templates401", "GET", TEMPLATES);
        expect(get(TEMPLATES), 1, "templatesAdminEmpty", "GET", TEMPLATES);
        publish();
        expect(post(PUBLISH), 1, "publishAdmin", "POST", PUBLISH);
        expect(get(TEMPLATES), 1, "templatesAdminFull", "GET", TEMPLATES);
        expect(get(GRANTS, releaseId), 1, "grantsEmpty", "GET", GRANTS);
    }

    @Test
    void assignmentsAreExplicitAndRevocableForEveryActor() throws Exception {
        setupAssignments();
        assertTrue(menu.canEnter(31));
        assertTrue(menu.canEnter(32));
        assertFalse(menu.canEnter(33));
        expect(get(GRANTS, releaseId), 1, "grantsBoth", "GET", GRANTS);
        expect(get(GRANTS, releaseId), 31, "grants403", "GET", GRANTS);
        expect(post(PUBLISH), 31, "publish403", "POST", PUBLISH);
        expect(get(TEMPLATES), 31, "templates", "GET", TEMPLATES);
        expect(get(TEMPLATES), 32, "templatesReview", "GET", TEMPLATES);
        expect(get(TEMPLATES), 33, "templatesEmpty", "GET", TEMPLATES);
        expect(get(CHANNELS, releaseId), 31, "channels", "GET", CHANNELS);
        expect(get(CHANNELS, releaseId), 32, "channels403", "GET", CHANNELS);
        db.update("UPDATE tb_device_channel SET status=0 WHERE device_id='device-A'");
        expect(get(CHANNELS, releaseId), 31, "channelsOffline", "GET", CHANNELS);
        expect(write(TASKS, source("offline")), 31, "start409", "POST", TASKS);
        expect(write(PREVIEW, source(null)), 31, "preview409", "POST", PREVIEW);
        grant("revoke");
        expect(get(GRANTS, releaseId), 1, "grantsReview", "GET", GRANTS);
        assertFalse(menu.canEnter(31));
        grant("revokeReview");
        expect(get(GRANTS, releaseId), 1, "grantsEmpty", "GET", GRANTS);
        assertFalse(menu.canEnter(32));
    }

    @Test
    void administratorControlsAndReviewsAcrossOwners() throws Exception {
        setupAssignments();
        start();
        expect(get(TASKS), 1, "tasksAdminAccepted", "GET", TASKS);
        assertTrue(review.canReview(1, taskId));
        expect(write(TASKS, source("existing")), 1, "start", "POST", TASKS);
        expect(write(TASKS, source("existing")), 1, "start", "POST", TASKS);
        control("PAUSE", 1, "control");
        assertEquals("PAUSED", state());
        control("RESUME", 1, "control");
        assertEquals("RUNNING", state());
        control("STOP", 1, "control");
        assertEquals("CANCELLING", state());
        assertEquals("31", db.queryForObject("SELECT owner_id FROM tb_biz_task WHERE task_id=?", String.class, taskId));
        db.update("UPDATE tb_user SET status=0 WHERE id=1");
        assertFalse(review.canReview(1, taskId));
        expect(get(TASKS), 1, "tasks403", "GET", TASKS);
        control("STOP", 1, "control403");
    }

    @Test
    void administratorStartsWithoutAssignmentAndRetainsLiveChecks() throws Exception {
        setupAssignments();
        grant("revoke");
        grant("revokeReview");
        expect(get(GRANTS, releaseId), 1, "grantsEmpty", "GET", GRANTS);
        expect(get(CHANNELS, releaseId), 1, "channels", "GET", CHANNELS);
        var reply = exchange(write(TASKS, source("admin")), 1, 200);
        taskId = reply.getJSONObject("data").getString("taskId");
        assertEquals(expected("start", "POST", TASKS), reply);
        var claim = claim();
        assertEquals(VisionStateMutationResult.Status.BASELINED, apply(claim, "first", true, 0).status());
        db.update("UPDATE tb_user SET status=0 WHERE id=1");
        assertFalse(apply(claim, "last", false, 1).accepted());
    }

    @Test
    void ordinaryStartIsScopedAndReplayedAndControlIsOwnerOnly() throws Exception {
        setupAssignments();
        start();
        expect(write(TASKS, source("one")), 31, "start", "POST", TASKS);
        expect(write(TASKS, source("two")), 31, "start", "POST", TASKS);
        expect(write(TASKS, source("one")), 32, "start403", "POST", TASKS);
        expect(write(TASKS, source(" ")), 31, "start400", "POST", TASKS);
        expect(get(TASKS), 31, "tasksAccepted", "GET", TASKS);
        expect(get(TASKS), 33, "tasksEmpty", "GET", TASKS);
        expect(get(TASKS).param("pageSize", "101"), 31, "tasks400", "GET", TASKS);
        assertTrue(review.canReview(32, taskId));
        assertFalse(review.canReview(31, taskId));
        assertTrue(review.canReview(1, taskId));
        assertFalse(review.canReview(32, "vplan_wrong"));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tb_vision_pipeline_task", Integer.class));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tb_biz_task_execution WHERE task_id=?", Integer.class, taskId));
        control("PAUSE", 32, "control403");
        control("PAUSE", 31, "control");
        control("PAUSE", 31, "control");
        assertEquals("PAUSED", state());
        control("RESUME", 31, "control");
        control("RESUME", 31, "control");
        assertEquals("RUNNING", state());
        control("STOP", 31, "control");
        control("STOP", 31, "control");
        assertEquals("CANCELLING", state());
        control("RESUME", 31, "control409");
        grant("revoke");
        expect(write(TASKS, source("one")), 31, "start403", "POST", TASKS);
        expect(get(TASKS), 31, "tasksEmpty", "GET", TASKS);
        control("STOP", 31, "control403");
        assertTrue(review.canReview(32, taskId));
        grant("revokeReview");
        assertFalse(review.canReview(32, taskId));
        expect(get(TASKS), 32, "tasksEmpty", "GET", TASKS);
    }

    @Test
    void activeSourceIsExclusiveAndReplaysIncludeTheOriginalSource() throws Exception {
        setupAssignments();
        start();
        var grant = fixture("grant", "POST", GRANTS);
        grant.put("userId", "33");
        exchange(write(GRANTS, grant, releaseId), 1, 200);
        expect(write(TASKS, source("one")), 33, "start409", "POST", TASKS);
        expect(get(TASKS), 33, "tasksEmpty", "GET", TASKS);
        db.update("INSERT INTO tb_device_channel(device_id,channel_id,status,name) VALUES ('device-A','other',1,'other')");
        var second = source("one");
        second.put("channelId", "other");
        expect(write(TASKS, second), 31, "start403", "POST", TASKS);
        grant.put("userId", "31");
        grant.put("channelId", "other");
        exchange(write(GRANTS, grant, releaseId), 1, 200);
        expect(write(TASKS, second), 31, "start409", "POST", TASKS);
        second.put("idempotencyKey", "another");
        var next = exchange(write(TASKS, second), 31, 200).getJSONObject("data").getString("taskId");
        assertNotEquals(taskId, next);
        var page = exchange(get(TASKS).param("pageSize", "1"), 31, 200).getJSONObject("data");
        assertEquals(2, page.getIntValue("total"));
        assertEquals(1, page.getJSONArray("items").size());
        var reviewed = exchange(get(TASKS), 32, 200).getJSONObject("data");
        assertEquals(1, reviewed.getIntValue("total"));
        assertEquals(taskId, reviewed.getJSONArray("items").getJSONObject(0).getString("taskId"));
        assertFalse(review.canReview(32, next));
    }

    @Test
    void invalidWritesAndLossOfExistingCameraPermissionDoNotChangeTheTask() throws Exception {
        setupAssignments();
        start();
        var grant = fixture("grant", "POST", GRANTS);
        grant.put("canUse", "false");
        expect(write(GRANTS, grant, releaseId), 1, "grant400", "POST", GRANTS);
        grant.put("canUse", true);
        grant.put("userId", "99999");
        expect(write(GRANTS, grant, releaseId), 1, "grant404", "POST", GRANTS);
        expect(get(GRANTS, releaseId), 1, "grantsBoth", "GET", GRANTS);
        expect(write(PREVIEW, source("extra")), 31, "preview400", "POST", PREVIEW);
        expect(write(TASKS, source("a".repeat(129))), 31, "start400", "POST", TASKS);
        control("RESTART", 31, "control400");
        db.update("DELETE FROM tb_role_menu WHERE role_id=31 AND menu_id IN (SELECT id FROM tb_menu WHERE permission='Device:Cmd:Live')");
        assertFalse(menu.canEnter(31));
        expect(get(TEMPLATES), 31, "templatesEmpty", "GET", TEMPLATES);
        expect(write(TASKS, source("one")), 31, "start403", "POST", TASKS);
        expect(get(TASKS), 31, "tasksEmpty", "GET", TASKS);
        control("PAUSE", 31, "control403");
        assertEquals("RUNNING", state());
        assertTrue(review.canReview(32, taskId));
    }

    @Test
    @Order(Integer.MAX_VALUE - 1)
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
    void simultaneousFirstPublicationsReturnTheSameRelease() throws Exception {
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tb_vision_orchestration", Integer.class));
        var gate = new CyclicBarrier(2);
        Callable<String> publishOnce = () -> {
            gate.await(10, TimeUnit.SECONDS);
            return exchange(post(PUBLISH), 1, 200).getJSONObject("data").getString("releaseId");
        };
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(publishOnce);
            var second = pool.submit(publishOnce);
            String winner = first.get(20, TimeUnit.SECONDS);
            assertNotNull(winner);
            assertEquals(winner, second.get(20, TimeUnit.SECONDS));
            assertEquals(List.of(winner), db.queryForList("SELECT published_revision_id FROM tb_vision_orchestration",
                String.class));
            assertEquals(List.of(winner), db.queryForList("SELECT revision_id FROM tb_vision_orchestration_revision",
                String.class));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @Order(Integer.MAX_VALUE)
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
    void simultaneousSameKeyStartsCommitOneExecutionAndBinding() throws Exception {
        // Worker transactions must see committed grants. The test profile gives every context its own SQLite file.
        setupAssignments();
        var gate = new CyclicBarrier(2);
        Callable<String> submit = () -> {
            var request = write(TASKS, source("concurrent"));
            gate.await(10, TimeUnit.SECONDS);
            return exchange(request, 31, 200).getJSONObject("data").getString("taskId");
        };
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(submit);
            var second = pool.submit(submit);
            String winner = first.get(20, TimeUnit.SECONDS);
            assertNotNull(winner);
            assertEquals(winner, second.get(20, TimeUnit.SECONDS));
            for (String table : List.of("tb_biz_task", "tb_biz_task_execution", "tb_vision_pipeline_task",
                "tb_vision_template_request")) {
                assertEquals(List.of(winner), db.queryForList("SELECT task_id FROM " + table, String.class));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void previewReadsOnlyEphemeralJpegAndDiscardsItsGrant() throws Exception {
        setupAssignments();
        var sample = fixture("preview", "POST", PREVIEW);
        byte[] jpeg = Base64.getDecoder().decode(sample.getString("imageBase64"));
        var released = new AtomicInteger();
        var lease = mock(CaptureStreamLease.class);
        when(lease.getNodeServerId()).thenReturn("test");
        when(lease.getSnapshotUrl()).thenReturn("rtsp://127.0.0.1/test");
        when(leases.acquire(any(), any())).thenReturn(lease);
        when(snapshots.capture(any())).thenAnswer(call -> new SnapshotContent(new ByteArrayInputStream(jpeg),
            jpeg.length, Instant.now(), released::incrementAndGet));
        when(supervisor.isReady(any())).thenReturn(true);
        var captured = new AtomicReference<PythonWorkerTransport.PythonWorkerJob>();
        when(worker.execute(any(), any(), any())).thenAnswer(call -> {
            PythonWorkerTransport.PythonWorkerJob job = call.getArgument(0);
            var prior = captured.getAndSet(job);
            assertArrayEquals(jpeg, images.read(job.imageAssetRef(), job.grant()).bytes());
            if (prior != null) db.update("DELETE FROM tb_vision_template_grant WHERE user_id=31");
            return PythonWorkerTransport.PythonWorkerResponse.success(Map.of("hasPerson", sample.getBoolean("hasPerson"),
                "confidence", sample.getDouble("confidence"), "imageAssetRef", job.imageAssetRef(),
                "observedAt", Instant.ofEpochMilli(sample.getLongValue("observedTime")).toString()));
        });
        expect(write(PREVIEW, source(null)), 32, "preview403", "POST", PREVIEW);
        var actual = exchange(write(PREVIEW, source(null)), 31, 200).getJSONObject("data");
        assertTrue(actual.getLongValue("elapsedMs") >= 0);
        sample.put("elapsedMs", actual.get("elapsedMs"));
        assertEquals(sample, actual);
        assertEquals(1, released.get());
        verify(lease).close();
        var job = captured.get();
        assertThrows(IOException.class, () -> images.read(job.imageAssetRef(), job.grant()));
        when(supervisor.isReady(any())).thenReturn(false);
        expect(write(PREVIEW, source(null)), 31, "preview503", "POST", PREVIEW);
        assertEquals(2, released.get());
        when(supervisor.isReady(any())).thenReturn(true);
        expect(write(PREVIEW, source(null)), 31, "preview403", "POST", PREVIEW);
        var revoked = captured.get();
        assertNotSame(job, revoked);
        assertThrows(IOException.class, () -> images.read(revoked.imageAssetRef(), revoked.grant()));
        assertEquals(3, released.get());
        verify(lease, times(3)).close();
        var admin = exchange(write(PREVIEW, source(null)), 1, 200).getJSONObject("data");
        assertEquals(sample.getString("imageBase64"), admin.getString("imageBase64"));
        for (String table : List.of("tb_biz_task", "tb_vision_pipeline_state", "tb_vision_plugin_event", "tb_image_asset")) {
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
        }
    }

    @Test
    void activeGrantIsRequiredAtHeartbeatCheckpointAndCommitEvenAfterRegrant() throws Exception {
        setupAssignments();
        start();
        var claim = claim();
        var now = LocalDateTime.now();
        assertTrue(executions.renew(claim.executionId(), claim.token(), now, now.plusMinutes(1)));
        grant("revokeReview");
        assertFalse(review.canReview(32, taskId));
        assertEquals(VisionStateMutationResult.Status.BASELINED, apply(claim, "first", true, 0).status());
        control("PAUSE", 31, "control");
        db.update("UPDATE tb_user SET status=0 WHERE id=31");
        grant("revoke");
        db.update("UPDATE tb_user SET status=1 WHERE id=31");
        assertFalse(executions.renew(claim.executionId(), claim.token(), now, now.plusMinutes(1)));
        assertEquals("CANCELLING", state());
        assertTrue(executions.accessRevoked(claim));
        assertThrows(VisionPipelineExecutionManager.LostClaim.class,
            () -> executions.ready(claim, "late", "asset", "asset_late", "plan"));
        grant("grant");
        assertTrue(executions.accessRevoked(claim));
        assertEquals("LEASE_EXPIRED", apply(claim, "late", false, 1).errorCode().name());
        assertEquals(1L, states.current(taskId, "publishEvent", "personPresence").version());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tb_vision_plugin_event", Integer.class));
    }

    @Test
    void onlyReviewersSeeChangesAndTheLastValidObservationSurvivesFailure() throws Exception {
        setupAssignments();
        start();
        var claim = claim();
        expect(get(TASKS), 31, "tasksWaiting", "GET", TASKS);
        expect(get(TASKS), 32, "tasksReviewEmpty", "GET", TASKS);
        assertEquals(VisionStateMutationResult.Status.BASELINED, apply(claim, "first", true, 0).status());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tb_vision_plugin_event", Integer.class));
        control("PAUSE", 31, "control");
        var changed = apply(claim, "last", false, 1);
        assertEquals(VisionStateMutationResult.Status.CHANGED, changed.status());
        expect(get(TASKS), 31, "tasksPaused", "GET", TASKS);
        control("RESUME", 31, "control");
        expect(get(TASKS), 31, "tasks", "GET", TASKS);
        executions.finish(claim, null, "VISION_PYTHON_WORKER_TIMEOUT", false);
        expect(get(TASKS), 31, "tasksDegraded", "GET", TASKS);
        executions.finish(claim, null, null, false);
        control("STOP", 31, "control");
        expect(get(TASKS), 31, "tasksStopping", "GET", TASKS);
        assertFalse(apply(claim, "tooLate", true, 2).accepted());
        db.update("UPDATE tb_biz_task SET state='CANCELLED' WHERE task_id=?", taskId);
        db.update("UPDATE tb_device_channel SET status=0 WHERE device_id='device-A'");
        db.update("UPDATE tb_vision_asset_retention_request SET status='SUCCEEDED' WHERE task_id=?", taskId);
        db.update("UPDATE tb_image_asset SET retention_policy='EVENT_EVIDENCE' WHERE owner_id=?", taskId);
        expect(get(TASKS), 31, "tasksStopped", "GET", TASKS);
        var expected = expected("tasksReview", "GET", TASKS);
        expected.getJSONObject("data").getJSONArray("items").getJSONObject(0).getJSONObject("latestEvent")
            .put("eventId", changed.eventId());
        assertEquals(expected, exchange(get(TASKS), 32, 200));
        assertTrue(review.canReview(32, taskId));
        db.update("UPDATE tb_user SET status=0 WHERE id=32");
        assertFalse(review.canReview(32, taskId));
        expect(get(TASKS), 32, "tasks403", "GET", TASKS);
    }

    @Test
    void latestEventAndReviewShareEvidenceBindingAndSurviveAMissingSource() throws Exception {
        setupAssignments();
        start();
        var claim = claim();
        assertEquals(VisionStateMutationResult.Status.BASELINED, apply(claim, "first", true, 0).status());
        var last = apply(claim, "last", false, 1);
        assertEquals(VisionStateMutationResult.Status.CHANGED, last.status());
        String events = TASKS + "/" + taskId + "/events";
        assertReviewMatchesSummary(events, last.eventId(), "PENDING");
        db.update("UPDATE tb_vision_asset_retention_request SET status='SUCCEEDED' WHERE task_id=?", taskId);
        assertReviewMatchesSummary(events, last.eventId(), "UNAVAILABLE");
        db.update("UPDATE tb_image_asset SET retention_policy='EVENT_EVIDENCE' WHERE owner_id=?", taskId);
        assertReviewMatchesSummary(events, last.eventId(), "READY");
        db.update("DELETE FROM tb_image_asset_source WHERE source_task_id=?", taskId);
        assertReviewMatchesSummary(events, last.eventId(), "UNAVAILABLE");
        exchange(get(events + "/" + last.eventId() + "/original"), 32, 404);
    }

    private void assertReviewMatchesSummary(String events, String id, String status) throws Exception {
        var page = exchange(get(TASKS), 32, 200).getJSONObject("data");
        assertEquals(1, page.getInteger("total"));
        var summary = page.getJSONArray("items").getJSONObject(0).getJSONObject("latestEvent");
        var detail = exchange(get(events), 32, 200).getJSONObject("data").getJSONArray("items").getJSONObject(0);
        assertEquals(id, detail.getString("eventId"));
        assertEquals(status, detail.getString("evidenceStatus"));
        assertEquals(detail, summary);
    }

    @Test
    void legacyTaskScopesAndSseExcludeOnlyTheNewTemplateTasks() throws Exception {
        setupAssignments();
        start();
        db.update("""
            INSERT INTO tb_biz_task(task_id,task_type,task_name,task_mode,state,planned_count,payload,
                payload_version,owner_type,owner_id,biz_key)
            VALUES ('btask_legacy','VISION_PIPELINE','legacy','ONCE','RUNNING',1,?,1,'USER','31',?)
            """, JSON.toJSONString(new JSONObject()), releaseId);
        db.update("""
            INSERT INTO tb_biz_task_execution(execution_id,task_id,state,planned_at,attempt_count,max_attempts)
            VALUES ('bexec_legacy','btask_legacy','PENDING',CURRENT_TIMESTAMP,0,3)
            """);
        var actor = auth.getUserByToken("actor33");
        actor.setPermissions(List.of("Task:Query", "Task:Control", "Image:Collection:Control"));
        var scope = authorization.queryScope(actor, null);
        assertNull(tasks.getByTaskId(taskId, scope));
        assertNull(tasks.getByTaskId(taskId, authorization.controlLookupScope(actor)));
        var page = tasks.getPage(null, scope, 1, 20);
        assertEquals(1, page.getTotal());
        assertEquals("btask_legacy", page.getRecords().get(0).getTaskId());
        assertNull(taskExecutions.getByExecutionId(executionId(), scope));
        var bus = mock(SseEventBus.class);
        var listener = new BusinessTaskSseEventListener(bus);
        var event = new BusinessTaskSseEvent();
        event.setTaskId(taskId);
        event.setTaskType("VISION_PIPELINE");
        event.setTopic("business.task.state");
        listener.onCommitted(event);
        verifyNoInteractions(bus);
        event.setTaskId("btask_legacy");
        listener.onCommitted(event);
        verify(bus).publish(any());
        assertNotNull(tasks.getByTaskId("btask_legacy", scope));
        assertNotNull(taskExecutions.getByExecutionId("bexec_legacy", scope));
        assertEquals(1, tasks.getStatistics(scope).getRunningCount());
    }

    @Test
    void repeatingTheAdditiveMigrationPreservesAssignmentsAndReplays() throws Exception {
        setupAssignments();
        start();
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.63-vision-template.sql"))
            .execute(db.getDataSource());
        expect(get(GRANTS, releaseId), 1, "grantsBoth", "GET", GRANTS);
        expect(write(TASKS, source("one")), 31, "start", "POST", TASKS);
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tb_vision_template_request", Integer.class));
    }
}
