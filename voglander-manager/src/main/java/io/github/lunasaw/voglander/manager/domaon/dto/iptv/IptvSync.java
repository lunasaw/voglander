package io.github.lunasaw.voglander.manager.domaon.dto.iptv;

import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

public final class IptvSync {
    private IptvSync() {}

    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    public enum Mode { FULL, INCREMENTAL }

    public enum Trigger { MANUAL, SCHEDULED }

    public record Claim(String taskId, String executionId, int attempt, Mode mode) {}

    public record Change(int added, int updated, int skipped) {}

    public record Log(Long id, String syncType, String triggerType, String status, LocalDateTime startTime,
                      LocalDateTime endTime, int addedCount, int updatedCount, int skippedCount,
                      String errorMessage, List<Detail> syncDetails) {}

    @Data
    @NoArgsConstructor
    public static class Detail {
        private String endpoint;
        private String status = "SKIPPED";
        private int count;
        private long elapsedMs;
        private int retries;
        private int addedCount;
        private int updatedCount;
        private int skippedCount;
        private int missingCount;
        private int duplicateCount;
        private int orphanCount;
        private String errorMessage;

        public Detail(String endpoint) {
            this.endpoint = endpoint;
        }

        public void record(Change change) {
            addedCount = change.added();
            updatedCount = change.updated();
            skippedCount = change.skipped();
        }

        public void fail(String message) {
            status = "FAILED";
            errorMessage = message;
            record(new Change(0, 0, 0));
        }
    }
}
