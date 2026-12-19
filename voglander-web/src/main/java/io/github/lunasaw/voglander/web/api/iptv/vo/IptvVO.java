package io.github.lunasaw.voglander.web.api.iptv.vo;

import java.util.List;

public final class IptvVO {
    private IptvVO() {}

    public record Page<T>(long total, List<T> items) {}

    public record Channel(Long id, String channelId, String name, String logo, String countryCode,
                          List<String> categoryIds, List<String> languageCodes, Long createTime, Long updateTime) {}

    public record Category(Long id, String categoryId, String name) {}

    public record Country(Long id, String countryCode, String name) {}

    public record Language(Long id, String languageCode, String name) {}

    public record Statistics(long channelCount, long categoryCount, long languageCount, long countryCount) {}

    public record CategoryCount(String categoryId, String name, long channelCount) {}

    public record CountryCount(String countryCode, String name, long channelCount) {}

    public record Receipt(long syncLogId) {}

    public record SyncLog(Long id, String syncType, String triggerType, String status, Long startTime,
                          Long endTime, int addedCount, int updatedCount, int skippedCount,
                          String errorMessage, List<Detail> syncDetails) {}

    public record Detail(String endpoint, String status, int count, long elapsedMs, int retries, int addedCount,
                         int updatedCount, int skippedCount, int missingCount, int duplicateCount, int orphanCount,
                         String errorMessage) {}
}
