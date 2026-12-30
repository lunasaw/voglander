package io.github.lunasaw.voglander.service.vision.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskExecutionDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskCompletionManager;

class VisionTemplateRevocationTest extends VisionPipelineContractSupport {
    @Autowired BizTaskCompletionManager completions;

    @Test
    void pausedPendingRevocationReleasesTheSourceForAnotherUserAndPreservesHistory() throws Exception {
        setupAssignments();
        start();
        String original = taskId;
        String execution = executionId();
        control("PAUSE", 31, "control");
        assertEquals("PENDING", executionState(execution));
        grant("revoke");
        assertEquals("CANCELLED", state());
        assertEquals("CANCELLED", executionState(execution));
        assertEquals("VISION_TEMPLATE_REVOKED", reason(original));
        assertEquals(1, db.queryForObject("SELECT cancelled_count FROM tb_biz_task WHERE task_id=?", Integer.class, original));
        assertTrue(review.canReview(32, original));
        expect(write(TASKS, source("one")), 31, "start403", "POST", TASKS);
        expect(write(TASKS, source("new")), 31, "start403", "POST", TASKS);
        control("RESUME", 31, "control403");
        var next = fixture("grant", "POST", GRANTS);
        next.put("userId", "33");
        exchange(write(GRANTS, next, releaseId), 1, 200);
        String takeover = exchange(write(TASKS, source("one")), 33, 200).getJSONObject("data").getString("taskId");
        assertNotEquals(original, takeover);
        grant("grant");
        grant("revoke");
        assertEquals("RUNNING", db.queryForObject("SELECT state FROM tb_biz_task WHERE task_id=?", String.class, takeover));
        assertNull(reason(takeover));
        assertEquals("CANCELLED", state());
        assertEquals(2, exchange(get(TASKS), 32, 200).getJSONObject("data").getIntValue("total"));
    }

    @Test
    void reviewRemovalLeavesUseAndOtherChannelsAloneAndRestoredUseStartsANewTask() throws Exception {
        setupAssignments();
        start();
        String original = taskId;
        grant("revokeReview");
        assertEquals("RUNNING", state());
        assertNull(reason(original));
        var both = fixture("grant", "POST", GRANTS);
        both.put("canReview", true);
        exchange(write(GRANTS, both, releaseId), 1, 200);
        grant("grant");
        assertEquals("RUNNING", state());
        assertNull(reason(original));
        db.update("INSERT INTO tb_device_channel(device_id,channel_id,status,name) VALUES ('device-A','other',1,'other')");
        var other = fixture("grant", "POST", GRANTS);
        other.put("channelId", "other");
        exchange(write(GRANTS, other, releaseId), 1, 200);
        var second = source("second");
        second.put("channelId", "other");
        String otherTask = exchange(write(TASKS, second), 31, 200).getJSONObject("data").getString("taskId");
        grant("revoke");
        assertEquals("CANCELLED", state());
        assertNull(reason(otherTask));
        assertEquals("RUNNING", db.queryForObject("SELECT state FROM tb_biz_task WHERE task_id=?", String.class, otherTask));
        grant("grant");
        expect(write(TASKS, source("one")), 31, "start", "POST", TASKS);
        String fresh = exchange(write(TASKS, source("fresh")), 31, 200).getJSONObject("data").getString("taskId");
        assertNotEquals(original, fresh);
        assertNull(reason(fresh));
        assertEquals("CANCELLED", state());
    }

    @Test
    void revokingAnInFlightClaimWaitsForTheWorkerAndRejectsLateFrames() throws Exception {
        setupAssignments();
        start();
        var active = claim();
        assertTrue(apply(active, "baseline", true, 0).accepted());
        grant("revoke");
        assertEquals("CANCELLING", state());
        assertEquals("RUNNING", executionState(active.executionId()));
        assertEquals("VISION_TEMPLATE_REVOKED", reason(taskId));
        assertFalse(apply(active, "late", false, 1).accepted());
        assertEquals(1, states.current(taskId, "publishEvent", "personPresence").version());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tb_vision_plugin_event", Integer.class));
        var command = new BizTaskExecutionDTO();
        command.setExecutionId(active.executionId());
        command.setTaskId(taskId);
        command.setClaimToken(active.token());
        command.setAttemptCount(active.attempt());
        command.setScheduleVersion(Math.toIntExact(active.scheduleVersion()));
        var finished = completions.completeCancellableCancellation(command, "worker1", LocalDateTime.now());
        assertEquals("CANCELLED", finished.getState());
        assertEquals("CANCELLED", executionState(active.executionId()));
        assertTrue(review.canReview(32, taskId));
    }

    @Test
    void revokingUseDoesNotRewriteAnAlreadyStoppedTask() throws Exception {
        setupAssignments();
        start();
        control("STOP", 31, "control");
        tasks.reconcileCancellation(taskId);
        assertEquals("CANCELLED", state());
        var version = db.queryForObject("SELECT version FROM tb_biz_task WHERE task_id=?", Integer.class, taskId);
        grant("revoke");
        assertEquals("CANCELLED", state());
        assertEquals(version, db.queryForObject("SELECT version FROM tb_biz_task WHERE task_id=?", Integer.class, taskId));
        assertNull(reason(taskId));
        assertTrue(review.canReview(32, taskId));
    }

    private String executionState(String id) {
        return db.queryForObject("SELECT state FROM tb_biz_task_execution WHERE execution_id=?", String.class, id);
    }

    private String reason(String id) {
        return db.queryForObject("SELECT blocked_reason FROM tb_vision_pipeline_task WHERE task_id=?", String.class, id);
    }
}
