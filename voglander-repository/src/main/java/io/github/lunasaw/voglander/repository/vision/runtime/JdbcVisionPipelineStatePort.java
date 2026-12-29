package io.github.lunasaw.voglander.repository.vision.runtime;

import java.time.ZoneOffset;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineState;
import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineStatePort;
import io.github.lunasaw.voglander.client.domain.vision.VisionStateMutationCommand;
import io.github.lunasaw.voglander.client.domain.vision.VisionStateMutationResult;
import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineStateMachine;
import io.github.lunasaw.voglander.repository.entity.vision.VisionPipelineStateDO;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionPipelineStateMapper;

/** SQLite/MySQL/PostgreSQL provider for the state CAS boundary. Event sinks can join the same transaction. */
@Repository
@ConditionalOnProperty(name = "voglander.vision.enabled", havingValue = "true")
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
        VisionPipelineStateDO row = mapper.selectByIdentity(command.taskId(), command.nodeId(), command.stateKey());
        VisionPipelineState before = row == null ? VisionPipelineState.unknown(command.taskId(), command.nodeId(), command.stateKey()) : toModel(row);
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
        target.setVersion(next.version()); target.setUpdateTime(next.lastObservedAt().atZone(ZoneOffset.UTC).toLocalDateTime());
        int changed = row == null ? mapper.insert(target) : mapper.updateCas(target);
        if (changed == 0) {
            return new VisionStateMutationResult(VisionStateMutationResult.Status.REJECTED, before, null,
                io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum.STATE_VERSION_CONFLICT);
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

    private static VisionPipelineState toModel(VisionPipelineStateDO row) {
        return new VisionPipelineState(row.getTaskId(), row.getNodeId(), row.getStateKey(), row.getValueJson(),
            row.getValueSha256(), row.getVersion() == null ? 0 : row.getVersion(),
            row.getLastObservedAt() == null ? null : row.getLastObservedAt().toInstant(java.time.ZoneOffset.UTC),
            row.getLastTransitionAt() == null ? null : row.getLastTransitionAt().toInstant(java.time.ZoneOffset.UTC),
            row.getLastEventId(), row.getFencingToken() == null ? 0 : row.getFencingToken());
    }
}
