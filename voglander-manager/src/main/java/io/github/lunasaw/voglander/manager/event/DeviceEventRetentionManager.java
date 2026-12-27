package io.github.lunasaw.voglander.manager.event;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.repository.event.DeviceEventStore;
import io.github.lunasaw.voglander.repository.event.DeviceEventStore.EventSignalRow;

/**
 * Manager-layer boundary for {@code tb_event_signal} detail-retention batches.
 * <p>
 * Insulates {@code voglander-service} from repository row types ({@code ARC-01} / {@code ORM-01}),
 * executes each batch in its own short independent write transaction ({@code REQUIRES_NEW}),
 * clears all 10 detail columns atomically while preserving the 7 permanent dedup columns,
 * never deletes rows, and never emits SSE notifications.
 */
@Component
public class DeviceEventRetentionManager {

    private static final Logger log = LoggerFactory.getLogger(DeviceEventRetentionManager.class);

    public record RetentionBatchResult(
        int selected,
        int cleared,
        int skippedAlreadyCleared,
        int skippedClockRollback,
        int skippedNotEligible
    ) {
        public static RetentionBatchResult empty() {
            return new RetentionBatchResult(0, 0, 0, 0, 0);
        }
    }

    private final DeviceEventStore store;

    public DeviceEventRetentionManager(DeviceEventStore store) {
        this.store = Objects.requireNonNull(store, "store must not be null");
    }

    /**
     * Selects up to {@code batchSize} eligible signals with {@code detail_cleared_at IS NULL AND received_at < cutoff}
     * ordered by {@code (received_at ASC, signal_id ASC)} and clears their 10 detail columns in a single
     * short independent write transaction ({@code REQUIRES_NEW}).
     */
    public RetentionBatchResult clearSignalDetailsBatch(Instant now, Instant cutoff, int batchSize) {
        Objects.requireNonNull(now, "now must not be null");
        Objects.requireNonNull(cutoff, "cutoff must not be null");
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be >= 1");
        }
        String nowUtc30 = EventUtcTimestamps.format(now);
        String cutoffUtc30 = EventUtcTimestamps.format(cutoff);

        return store.executeInNewWriteTransaction(() -> {
            List<String> candidateIds = store.findRetentionCandidateIds(cutoffUtc30, batchSize);
            if (candidateIds.isEmpty()) {
                return RetentionBatchResult.empty();
            }

            int cleared = 0;
            int skippedAlreadyCleared = 0;
            int skippedClockRollback = 0;
            int skippedNotEligible = 0;

            for (String signalId : candidateIds) {
                int updated = store.clearSignalDetailsConditional(signalId, cutoffUtc30, nowUtc30);
                if (updated == 1) {
                    cleared++;
                    continue;
                }
                Optional<EventSignalRow> current = store.findSignalById(signalId);
                if (current.isEmpty() || current.get().detailClearedAt() != null) {
                    skippedAlreadyCleared++;
                } else if (nowUtc30.compareTo(current.get().receivedAt()) < 0) {
                    skippedClockRollback++;
                    log.warn("Skipped signal detail clear due to clock rollback (now < received_at): signalId={}",
                        signalId);
                } else {
                    skippedNotEligible++;
                }
            }
            return new RetentionBatchResult(
                candidateIds.size(), cleared, skippedAlreadyCleared, skippedClockRollback, skippedNotEligible);
        });
    }
}
