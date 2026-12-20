package io.github.lunasaw.voglander.web.api.recording;

import io.github.lunasaw.voglander.repository.entity.RecordingPlanDO;
import io.github.lunasaw.voglander.repository.entity.RecordingRunDO;
import io.github.lunasaw.voglander.repository.mapper.RecordingPlanMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.dao.DuplicateKeyException;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** In-memory storage boundary for the HTTP contract. Production manager conversions, versions and leases remain active. */
final class RecordingPlanRows {
    final RecordingPlanMapper mapper = mock(RecordingPlanMapper.class);
    final Map<Long, RecordingPlanDO> plans = new LinkedHashMap<>();
    final Map<String, RecordingRunDO> runs = new LinkedHashMap<>();

    RecordingPlanRows() {
        when(mapper.insert(any(RecordingPlanDO.class))).thenAnswer(call -> {
            RecordingPlanDO row = call.getArgument(0);
            if (plans.values().stream().anyMatch(p -> p.getProtocol().equals(row.getProtocol())
                && p.getDeviceId().equals(row.getDeviceId()) && p.getChannelId().equals(row.getChannelId()))) {
                throw new DuplicateKeyException("source");
            }
            row.setId(plans.size() + 1L);
            row.setRevision(1L);
            row.setNextDue(0L);
            row.setLeaseUntil(0L);
            row.setRunState("STOPPED");
            plans.put(row.getId(), row);
            return 1;
        });
        when(mapper.findSource(anyString(), anyString(), anyString())).thenAnswer(call -> plans.values().stream()
            .filter(p -> p.getProtocol().equals(call.getArgument(0)) && p.getDeviceId().equals(call.getArgument(1))
                && p.getChannelId().equals(call.getArgument(2))).map(RecordingPlanDO::getId).findFirst().orElse(null));
        when(mapper.selectById(anyLong())).thenAnswer(call -> plans.get(call.getArgument(0)));
        when(mapper.page(anyLong(), anyInt(), anyInt())).thenAnswer(call -> plans.values().stream()
            .filter(p -> p.getId() > call.<Long>getArgument(0))
            .filter(p -> "GB28181".equals(p.getProtocol()) || call.<Integer>getArgument(2) == 1)
            .limit(call.<Integer>getArgument(1)).toList());
        when(mapper.revise(any())).thenAnswer(call -> {
            RecordingPlanDO patch = call.getArgument(0);
            var p = plans.get(patch.getId());
            if (!Objects.equals(patch.getRevision(), p.getRevision())) return 0;
            p.setRevision(p.getRevision() + 1);
            p.setZoneId(patch.getZoneId());
            p.setWeekdays(patch.getWeekdays());
            p.setStartAt(patch.getStartAt());
            p.setEndAt(patch.getEndAt());
            p.setEnabled(patch.getEnabled());
            if (p.getEnabled() == 0 && p.getRunId() != null) p.setRunState("STOPPING");
            p.setNextDue(0L);
            return 1;
        });
        when(mapper.due(anyLong())).thenAnswer(call -> plans.values().stream()
            .filter(p -> p.getNextDue() <= call.<Long>getArgument(0) && p.getLeaseUntil() <= call.<Long>getArgument(0))
            .filter(p -> p.getEnabled() == 1 || !"STOPPED".equals(p.getRunState())).toList());
        when(mapper.advance(anyLong(), anyLong(), anyLong(), anyLong())).thenAnswer(call -> {
            var p = plans.get(call.getArgument(0));
            if (!p.getRevision().equals(call.getArgument(1)) || !p.getNextDue().equals(call.getArgument(2))) return 0;
            p.setNextDue(call.getArgument(3));
            return 1;
        });
        when(mapper.claim(anyLong(), anyLong(), anyString(), anyLong(), anyLong())).thenAnswer(call -> {
            var p = plans.get(call.getArgument(0));
            if (!p.getRevision().equals(call.getArgument(1)) || p.getLeaseUntil() > call.<Long>getArgument(3)) return 0;
            p.setOwnerToken(call.getArgument(2));
            p.setLeaseUntil(call.getArgument(4));
            return 1;
        });
        when(mapper.transition(anyLong(), anyString(), any(), anyString(), any(), anyLong(), anyLong())).thenAnswer(call -> {
            var p = plans.get(call.getArgument(0));
            if (!Objects.equals(p.getOwnerToken(), call.getArgument(1)) || p.getLeaseUntil() <= call.<Long>getArgument(5)) return 0;
            p.setRunId(call.getArgument(2));
            p.setRunState(call.getArgument(3));
            p.setOwnerToken(call.getArgument(4));
            p.setLeaseUntil(call.getArgument(6));
            return 1;
        });
        when(mapper.start(any())).thenAnswer(call -> {
            RecordingRunDO row = call.getArgument(0);
            runs.put(row.getRunId(), row);
            return 1;
        });
        when(mapper.run(anyString())).thenAnswer(call -> runs.get(call.getArgument(0)));
        when(mapper.bind(anyString(), any(), any(), anyString(), anyLong(), anyString())).thenAnswer(call -> {
            var run = runs.get(call.getArgument(0));
            if (run.getClosedAt() != null || run.getStreamName() != null) return 0;
            run.setLiveId(call.getArgument(1));
            run.setAcquisition(call.getArgument(2));
            run.setNodeId(call.getArgument(3));
            run.setNodePk(call.getArgument(4));
            run.setStreamName(call.getArgument(5));
            return 1;
        });
        when(mapper.ownProxy(anyString())).thenAnswer(call -> {
            runs.get(call.getArgument(0)).setProxyOwned(1);
            return 1;
        });
        when(mapper.close(anyString(), anyLong())).thenAnswer(call -> {
            runs.get(call.getArgument(0)).setClosedAt(call.getArgument(1));
            return 1;
        });
    }
}
