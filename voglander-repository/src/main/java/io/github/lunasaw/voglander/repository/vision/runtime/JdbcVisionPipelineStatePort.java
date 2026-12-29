package io.github.lunasaw.voglander.repository.vision.runtime;

import java.time.ZoneOffset;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineState;
import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineStatePort;
import io.github.lunasaw.voglander.client.domain.vision.VisionStateMutationCommand;
import io.github.lunasaw.voglander.client.domain.vision.VisionStateMutationResult;
import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineStateMachine;
import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineRuntimeContext;
import io.github.lunasaw.voglander.repository.entity.vision.VisionPipelineStateDO;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionPipelineStateMapper;
import com.alibaba.fastjson2.JSON;

/** SQLite/MySQL/PostgreSQL provider for the state CAS boundary. Event sinks can join the same transaction. */
@Repository
@ConditionalOnExpression("${voglander.vision-runtime.enabled:false} || ${voglander.vision.enabled:false}")
public class JdbcVisionPipelineStatePort implements VisionPipelineStatePort {
    private final VisionPipelineStateMapper mapper;
    private final JdbcTemplate jdbc;
    private final VisionPipelineStateMachine machine = new VisionPipelineStateMachine();

    public JdbcVisionPipelineStatePort(VisionPipelineStateMapper mapper, JdbcTemplate jdbc) {
        this.mapper = mapper;
        this.jdbc = jdbc;
    }

    @Override
    public VisionPipelineState current(String taskId, String nodeId, String stateKey) {
        VisionPipelineStateDO row = mapper.selectByIdentity(taskId, nodeId, stateKey);
        return row == null ? VisionPipelineState.unknown(taskId, nodeId, stateKey) : toModel(row);
    }

    @Override
    @Transactional
    public synchronized VisionStateMutationResult mutate(VisionStateMutationCommand command) {
        return mutate(command, null);
    }

    @Override
    @Transactional
    public synchronized VisionStateMutationResult mutate(VisionStateMutationCommand command,
        VisionPipelineRuntimeContext context) {
        VisionPipelineStateDO row = mapper.selectByIdentity(command.taskId(), command.nodeId(), command.stateKey());
        VisionPipelineState before = row == null ? VisionPipelineState.unknown(command.taskId(), command.nodeId(), command.stateKey()) : toModel(row);
        if (context != null) {
            var leaseError = validateLease(command, context);
            if (leaseError != null) return rejected(before, leaseError);
        }
        // A state row is authoritative for the current fence. A missing row is created only by its first owner.
        if (row != null && command.fencingToken() < row.getFencingToken()) {
            return new VisionStateMutationResult(VisionStateMutationResult.Status.REJECTED, before, null,
                io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum.STALE_FENCING_TOKEN);
        }
        if (command.expectedVersion() >= 0 && command.expectedVersion() != before.version()) {
            return new VisionStateMutationResult(VisionStateMutationResult.Status.REJECTED, before, null,
                io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum.STATE_VERSION_CONFLICT);
        }
        if (command.transitionKey() != null && !command.transitionKey().isBlank()) {
            var existing = jdbc.query("SELECT transition_digest,event_id FROM tb_vision_pipeline_transition WHERE transition_key=?",
                (rs, index) -> new String[] {rs.getString(1), rs.getString(2)}, command.transitionKey());
            if (!existing.isEmpty()) {
                var row0 = existing.get(0);
                var code = row0[0].equals(command.transitionDigest())
                    ? io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum.TRANSITION_DUPLICATE
                    : io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum.TRANSITION_DIGEST_CONFLICT;
                return new VisionStateMutationResult(code == io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum.TRANSITION_DUPLICATE
                    ? VisionStateMutationResult.Status.DUPLICATE : VisionStateMutationResult.Status.REJECTED, before, row0[1], code);
            }
        }
        if (command.observed() == null) {
            return new VisionStateMutationResult(VisionStateMutationResult.Status.UNCHANGED, before, null,
                io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum.NONE);
        }
        boolean changedValue = !VisionPipelineState.sha256(Boolean.toString(command.observed()))
            .equals(before.valueSha256());
        if (context != null && changedValue && !validateAsset(command, context)) {
            return rejected(before, io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum.ASSET_NOT_READY);
        }
        machine.acquireLease(command.taskId(), command.fencingToken());
        machine.sync(before);
        VisionStateMutationResult result = machine.apply(command.taskId(), command.nodeId(), command.stateKey(),
            command.observed(), before.version(), command.fencingToken(), command.transitionKey(),
            command.transitionDigest(), command.eventId(), command.observedAt());
        if (!result.accepted() || result.status() == VisionStateMutationResult.Status.DUPLICATE) return result;
        if (result.status() == VisionStateMutationResult.Status.UNCHANGED) {
            if (command.transitionKey() != null && !command.transitionKey().isBlank()) {
                jdbc.update("INSERT INTO tb_vision_pipeline_transition(transition_key,transition_digest,event_id,task_id,fencing_token,created_at) VALUES(?,?,?,?,?,?)",
                    command.transitionKey(), command.transitionDigest(), command.eventId(), command.taskId(),
                    command.fencingToken(), command.observedAt().toString());
            }
            return result;
        }
        VisionPipelineState next = result.state();
        VisionPipelineStateDO target = row == null ? new VisionPipelineStateDO() : row;
        target.setStateId(row == null ? UUID.randomUUID().toString() : row.getStateId());
        target.setTaskId(command.taskId()); target.setNodeId(command.nodeId()); target.setStateKey(command.stateKey());
        target.setValueType("BOOLEAN"); target.setValueJson(next.valueJson()); target.setValueSha256(next.valueSha256());
        target.setLastObservedAt(next.lastObservedAt().atZone(ZoneOffset.UTC).toLocalDateTime());
        target.setLastTransitionAt(next.lastTransitionAt() == null ? null : next.lastTransitionAt().atZone(ZoneOffset.UTC).toLocalDateTime());
        target.setLastEventId(next.lastEventId()); target.setFencingToken(command.fencingToken());
        // updateCas expects the old version in its WHERE predicate. The new version
        // is written by SQL as version+1, while inserts use the first version.
        target.setVersion(row == null ? next.version() : before.version());
        target.setUpdateTime(next.lastObservedAt().atZone(ZoneOffset.UTC).toLocalDateTime());
        int changed = row == null ? mapper.insert(target) : mapper.updateCas(target);
        if (changed == 0) {
            return new VisionStateMutationResult(VisionStateMutationResult.Status.REJECTED, before, null,
                io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum.STATE_VERSION_CONFLICT);
        }
        if (context != null && result.status() == VisionStateMutationResult.Status.CHANGED) {
            appendEventAndRetention(command, context, before);
        }
        if (command.transitionKey() != null && !command.transitionKey().isBlank()) {
            try {
                jdbc.update("INSERT INTO tb_vision_pipeline_transition(transition_key,transition_digest,event_id,task_id,fencing_token,created_at) VALUES(?,?,?,?,?,?)",
                    command.transitionKey(), command.transitionDigest(), command.eventId(), command.taskId(),
                    command.fencingToken(), command.observedAt().toString());
            } catch (DataAccessException duplicate) {
                var existing = jdbc.query("SELECT transition_digest,event_id FROM tb_vision_pipeline_transition WHERE transition_key=?",
                    (rs, index) -> new String[] {rs.getString(1), rs.getString(2)}, command.transitionKey());
                if (!existing.isEmpty() && !existing.get(0)[0].equals(command.transitionDigest())) {
                    throw new IllegalStateException("transition digest conflict", duplicate);
                }
            }
        }
        return result;
    }

    private VisionStateMutationResult rejected(VisionPipelineState before,
        io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum code) {
        return new VisionStateMutationResult(VisionStateMutationResult.Status.REJECTED, before, null, code);
    }

    private io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum validateLease(
        VisionStateMutationCommand command, VisionPipelineRuntimeContext context) {
        if (command.fencingToken() <= 0) {
            return io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum.STALE_FENCING_TOKEN;
        }
        var rows = jdbc.query("""
            SELECT e.attempt_count,e.state,e.claim_token,e.lease_until,e.schedule_version,
                   t.schedule_version,t.state,p.fencing_token
            FROM tb_biz_task_execution e
            JOIN tb_biz_task t ON t.task_id=e.task_id
            JOIN tb_vision_pipeline_task p ON p.task_id=e.task_id
            WHERE e.execution_id=? AND e.task_id=?
            """, (rs, i) -> new LeaseFacts(rs.getLong(1), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getLong(5), rs.getLong(6), rs.getString(7), rs.getLong(8)),
            context.executionId(), command.taskId());
        if (rows.isEmpty()) return io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum.LEASE_EXPIRED;
        LeaseFacts facts = rows.get(0);
        if (facts.attempt() != context.attempt() || !"RUNNING".equals(facts.executionState())
            || facts.claimToken() == null || !java.security.MessageDigest.isEqual(
                facts.claimToken().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                context.claimToken().getBytes(java.nio.charset.StandardCharsets.UTF_8))
            || facts.scheduleVersion() != context.scheduleVersion()
            || facts.taskScheduleVersion() != context.scheduleVersion()
            || !("RUNNING".equals(facts.taskState()) || "PAUSED".equals(facts.taskState()))
            || facts.fencingToken() != command.fencingToken()) {
            return facts.fencingToken() != command.fencingToken()
                ? io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum.STALE_FENCING_TOKEN
                : io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum.LEASE_EXPIRED;
        }
        var lease = parseDateTime(facts.leaseUntil());
        return lease == null || !lease.isAfter(context.now().atZone(java.time.ZoneOffset.systemDefault()).toLocalDateTime())
            ? io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum.LEASE_EXPIRED : null;
    }

    private boolean validateAsset(VisionStateMutationCommand command, VisionPipelineRuntimeContext context) {
        if (command.imageAssetRef() == null || command.imageAssetRef().isBlank()) return false;
        Integer count = jdbc.queryForObject("""
            SELECT COUNT(*) FROM tb_image_asset a JOIN tb_image_asset_source s ON s.asset_id=a.asset_id
            WHERE a.asset_id=? AND a.status='READY' AND s.source_type='VISION_FRAME'
              AND s.source_task_id=? AND s.source_entity_id=?
            """, Integer.class, command.imageAssetRef(), command.taskId(), context.frameId());
        return count != null && count == 1;
    }

    private void appendEventAndRetention(VisionStateMutationCommand command, VisionPipelineRuntimeContext context,
        VisionPipelineState before) {
        if (command.eventId() == null || command.eventId().isBlank()) {
            throw new IllegalArgumentException("event id is required for a transition");
        }
        var payload = new java.util.LinkedHashMap<String, Object>();
        payload.put("eventType", "voglander.person.presence.changed.v1");
        payload.put("displayName", "人员状态变化");
        payload.put("taskId", command.taskId());
        payload.put("observedAt", command.observedAt().toString());
        payload.put("transition", java.util.Map.of("from", Boolean.valueOf("true".equals(before.valueJson())),
            "to", command.observed()));
        payload.put("state", java.util.Map.of("code", command.observed() ? "PERSON_PRESENT" : "PERSON_ABSENT",
            "label", command.observed() ? "有人" : "无人", "value", command.observed()));
        payload.put("data", java.util.Map.of("hasPerson", command.observed()));
        payload.put("evidence", java.util.Map.of("imageAssetRef", command.imageAssetRef()));
        String canonical = JSON.toJSONString(payload);
        jdbc.update("UPDATE tb_vision_plugin_event_sequence SET event_cursor=event_cursor+1 WHERE counter_id=1");
        Long cursor = jdbc.queryForObject("SELECT event_cursor FROM tb_vision_plugin_event_sequence WHERE counter_id=1", Long.class);
        if (cursor == null) throw new IllegalStateException("missing vision event sequence");
        jdbc.update("""
            INSERT INTO tb_vision_plugin_event(event_cursor,site_key,execution_id,task_id,detector,event_id,
              accepted_attempt,accepted_at_ms,payload_sha256,canonical_payload) VALUES(?,?,?,?,?,?,?,?,?,?)
            """, cursor, context.siteKey(), context.executionId(), command.taskId(), command.nodeId(), command.eventId(),
            context.attempt(), context.now().toEpochMilli(), VisionPipelineState.sha256(canonical), canonical);
        jdbc.update("INSERT INTO tb_vision_plugin_event_outbox(event_cursor,site_key) VALUES(?,?)",
            cursor, context.siteKey());
        jdbc.update("""
            INSERT INTO tb_vision_pipeline_outbox_delivery(event_cursor,status,attempt_count,next_retry_at,last_error,update_time)
            VALUES(?, 'PENDING', 0, NULL, NULL, ?)
            """, cursor, localTime(context.now()));
        jdbc.update("""
            INSERT INTO tb_vision_asset_retention_request(request_id,asset_id,event_id,task_id,requested_policy,
              grace_until,status,attempt_count,next_retry_at,last_error,fencing_token,version,update_time)
            VALUES(?,?,?,?,? ,?, 'PENDING',0,NULL,NULL,?,0,?)
            """, "vr_" + command.eventId(), command.imageAssetRef(), command.eventId(), command.taskId(),
            "EVENT_EVIDENCE", localTime(context.now().plusSeconds(900)), command.fencingToken(), localTime(context.now()));
    }

    private static String localTime(java.time.Instant instant) {
        return instant.atZone(java.time.ZoneId.systemDefault()).toLocalDateTime().toString();
    }

    private static java.time.LocalDateTime parseDateTime(String value) {
        if (value == null || value.isBlank()) return null;
        try { return java.time.LocalDateTime.parse(value.replace(' ', 'T')); }
        catch (RuntimeException ignored) { return null; }
    }

    private record LeaseFacts(long attempt, String executionState, String claimToken, String leaseUntil,
                              long scheduleVersion, long taskScheduleVersion, String taskState, long fencingToken) { }

    private static VisionPipelineState toModel(VisionPipelineStateDO row) {
        return new VisionPipelineState(row.getTaskId(), row.getNodeId(), row.getStateKey(), row.getValueJson(),
            row.getValueSha256(), row.getVersion() == null ? 0 : row.getVersion(),
            row.getLastObservedAt() == null ? null : row.getLastObservedAt().toInstant(java.time.ZoneOffset.UTC),
            row.getLastTransitionAt() == null ? null : row.getLastTransitionAt().toInstant(java.time.ZoneOffset.UTC),
            row.getLastEventId(), row.getFencingToken() == null ? 0 : row.getFencingToken());
    }
}
