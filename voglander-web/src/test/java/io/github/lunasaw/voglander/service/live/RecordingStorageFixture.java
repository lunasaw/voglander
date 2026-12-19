package io.github.lunasaw.voglander.service.live;

import io.github.lunasaw.voglander.repository.entity.RecordingArchiveDO;
import io.github.lunasaw.voglander.repository.entity.RecordingStorageDO;
import io.github.lunasaw.voglander.repository.mapper.RecordingArchiveMapper;
import io.github.lunasaw.voglander.repository.mapper.RecordingStorageMapper;
import java.util.List;
import java.util.TreeMap;
import org.springframework.dao.DuplicateKeyException;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Persistence side of the contract, without a database or transaction manager. */
final class RecordingStorageFixture {
    final RecordingStorageMapper policies = mock(RecordingStorageMapper.class);
    final RecordingArchiveMapper archives = mock(RecordingArchiveMapper.class);
    final TreeMap<String, RecordingArchiveDO> rows = new TreeMap<>();
    RecordingStorageDO row;

    RecordingStorageFixture() {
        when(archives.record(any())).thenAnswer(call -> {
            RecordingArchiveDO item = call.getArgument(0);
            item.setState("ACTIVE");
            rows.putIfAbsent(item.getSegmentKey(), item);
            return 1;
        });
        when(archives.find(any())).thenAnswer(call -> rows.get(call.getArgument(0, String.class)));
        when(archives.page(any(), any(), anyInt())).thenAnswer(call -> rows.tailMap(call.getArgument(1, String.class), false)
            .values().stream().limit(call.getArgument(2, Integer.class)).toList());
        when(archives.claimDeletion(any(), anyLong())).thenAnswer(call -> {
            var item = rows.get(call.getArgument(0, String.class));
            if (!"ACTIVE".equals(item.getState()) || !"record-plan".equals(item.getApp())
                || item.getProtectedUntil() > call.getArgument(1, Long.class)
                || archives.readers(item.getSegmentKey()) != 0) return 0;
            item.setState("DELETING");
            return 1;
        });
        when(archives.finishDeletion(any(), any())).thenAnswer(call -> {
            var item = rows.get(call.getArgument(0, String.class));
            if (!"DELETING".equals(item.getState())) return 0;
            item.setState(call.getArgument(1));
            return 1;
        });
        when(policies.get(any())).thenAnswer(call ->
            row != null && row.getBindingKey().equals(call.getArgument(0)) ? row : null);
        when(policies.create(any(), any(), anyInt(), anyInt())).thenAnswer(call -> {
            if (row != null) throw new DuplicateKeyException("duplicate");
            row = new RecordingStorageDO();
            row.setBindingKey(call.getArgument(0));
            row.setNodeId(call.getArgument(1));
            row.setRetentionDays(call.getArgument(2));
            row.setEnabled(call.getArgument(3));
            row.setRevision(1L);
            row.setNextDue(0L);
            row.setScanAfter("");
            row.setLastSlot(0L);
            row.setLeaseUntil(0L);
            row.setRunRevision(0L);
            row.setRunState("IDLE");
            resetCounts();
            return 1;
        });
        when(policies.revise(any(), any(), anyLong(), anyInt(), anyInt())).thenAnswer(call -> {
            if (!row.getRevision().equals(call.getArgument(2)) || row.getPendingKey() != null) return 0;
            row.setRetentionDays(call.getArgument(3));
            row.setEnabled(call.getArgument(4));
            row.setRevision(row.getRevision() + 1);
            row.setOwnerToken(null);
            row.setNextDue(0L);
            row.setScanAfter("");
            if ("RUNNING".equals(row.getRunState())) {
                row.setRunState("FAILED");
                row.setFailedCount(row.getFailedCount() + 1);
            }
            return 1;
        });
        when(policies.due(anyLong())).thenAnswer(call -> row != null && row.getEnabled() == 1
            && row.getNextDue() <= call.getArgument(0, Long.class) && row.getPendingKey() == null
            && row.getLeaseUntil() <= call.getArgument(0, Long.class) ? List.of(row) : List.of());
        when(policies.submit(any(), anyLong(), anyLong(), anyLong(), anyLong())).thenAnswer(call -> {
            if (!row.getNextDue().equals(call.getArgument(2))) return 0;
            row.setNextDue(call.getArgument(4));
            return 1;
        });
        when(policies.claim(any(), anyLong(), anyLong(), any(), anyLong(), anyLong())).thenAnswer(call -> {
            if (!row.getRevision().equals(call.getArgument(1)) || !row.getNextDue().equals(call.getArgument(2))
                || row.getLastSlot() >= row.getNextDue() || row.getPendingKey() != null) return 0;
            row.setLastSlot(row.getNextDue());
            row.setRunRevision(row.getRevision());
            row.setRunState("RUNNING");
            row.setOwnerToken(call.getArgument(3));
            row.setLeaseUntil(call.getArgument(5));
            resetCounts();
            return 1;
        });
        when(policies.pin(any(), anyLong(), any(), any(), anyLong(), anyLong())).thenAnswer(call -> {
            if (!row.getRevision().equals(call.getArgument(1)) || row.getOwnerToken() == null
                || !row.getOwnerToken().equals(call.getArgument(2)) || row.getPendingKey() != null) return 0;
            row.setPendingKey(call.getArgument(3));
            row.setLeaseUntil(call.getArgument(5));
            return 1;
        });
        when(policies.release(any(), any(), any(), anyInt(), anyLong())).thenAnswer(call -> {
            if (!row.getPendingKey().equals(call.getArgument(2)) || !row.getOwnerToken().equals(call.getArgument(1))) return 0;
            row.setPendingKey(null);
            row.setDeletedCount(row.getDeletedCount() + call.getArgument(3, Integer.class));
            row.setDeletedBytes(row.getDeletedBytes() + call.getArgument(4, Long.class));
            return 1;
        });
        when(policies.finish(any(), any(), any(), anyInt())).thenAnswer(call -> {
            if (row.getOwnerToken() == null || !row.getOwnerToken().equals(call.getArgument(1))
                || row.getPendingKey() != null) return 0;
            row.setFailedCount(row.getFailedCount() + call.getArgument(3, Integer.class));
            row.setRunState(row.getFailedCount() > 0 ? "FAILED" : "SUCCEEDED");
            row.setOwnerToken(null);
            row.setLeaseUntil(0L);
            row.setScanAfter(call.getArgument(2));
            return 1;
        });
    }

    private void resetCounts() {
        row.setDeletedCount(0L);
        row.setDeletedBytes(0L);
        row.setFailedCount(0L);
    }
}
