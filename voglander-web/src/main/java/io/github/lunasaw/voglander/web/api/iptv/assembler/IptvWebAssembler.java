package io.github.lunasaw.voglander.web.api.iptv.assembler;

import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync;
import io.github.lunasaw.voglander.web.api.iptv.req.IptvChannelReq;
import io.github.lunasaw.voglander.web.api.iptv.vo.IptvVO;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;

public final class IptvWebAssembler {
    private IptvWebAssembler() {}

    public static IptvCatalog.Query query(IptvChannelReq input) {
        return new IptvCatalog.Query(input.getName(), input.getCategory(), codes(input.getCountry()),
            codes(input.getLanguage()));
    }

    private static List<String> codes(String input) {
        return StringUtils.hasText(input) ? List.of(input.split(",", -1)) : List.of();
    }

    public static IptvSync.Mode mode(String text) {
        return IptvSync.Mode.valueOf(text.toUpperCase(Locale.ROOT));
    }

    public static IptvVO.Channel channel(IptvCatalog.Channel row) {
        return new IptvVO.Channel(row.id(), row.channelId(), row.name(), row.logo(), row.countryCode(),
            row.categoryIds(), row.languageCodes(), epoch(row.createTime()), epoch(row.updateTime()));
    }

    public static IptvVO.Category category(IptvCatalog.Entry row) {
        return new IptvVO.Category(row.id(), row.code(), row.name());
    }

    public static IptvVO.Country country(IptvCatalog.Entry row) {
        return new IptvVO.Country(row.id(), row.code(), row.name());
    }

    public static IptvVO.Language language(IptvCatalog.Entry row) {
        return new IptvVO.Language(row.id(), row.code(), row.name());
    }

    public static IptvVO.Statistics statistics(IptvCatalog.Totals row) {
        return new IptvVO.Statistics(row.channelCount(), row.categoryCount(), row.languageCount(), row.countryCount());
    }

    public static IptvVO.CategoryCount categoryCount(IptvCatalog.Distribution row) {
        return new IptvVO.CategoryCount(row.code(), row.name(), row.channelCount());
    }

    public static IptvVO.CountryCount countryCount(IptvCatalog.Distribution row) {
        return new IptvVO.CountryCount(row.code(), row.name(), row.channelCount());
    }

    public static IptvVO.SyncLog log(IptvSync.Log row) {
        return new IptvVO.SyncLog(row.id(), row.syncType(), row.triggerType(), row.status(), epoch(row.startTime()),
            epoch(row.endTime()), row.addedCount(), row.updatedCount(), row.skippedCount(), row.errorMessage(),
            row.syncDetails().stream().map(IptvWebAssembler::detail).toList());
    }

    private static IptvVO.Detail detail(IptvSync.Detail row) {
        return new IptvVO.Detail(row.getEndpoint(), row.getStatus(), row.getCount(), row.getElapsedMs(), row.getRetries(),
            row.getAddedCount(), row.getUpdatedCount(), row.getSkippedCount(), row.getMissingCount(),
            row.getDuplicateCount(), row.getOrphanCount(), row.getErrorMessage());
    }

    private static Long epoch(LocalDateTime timestamp) {
        return timestamp == null ? null : timestamp.atZone(IptvSync.ZONE).toInstant().toEpochMilli();
    }
}
