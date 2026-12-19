package io.github.lunasaw.voglander.manager.manager.iptv;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.manager.assembler.IptvCatalogAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Channel;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Dimension;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Distribution;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Entry;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Listing;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Query;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Totals;
import io.github.lunasaw.voglander.repository.domain.iptv.IptvFilter;
import io.github.lunasaw.voglander.repository.mapper.IptvChannelMapper;
import io.github.lunasaw.voglander.repository.mapper.IptvSyncLogMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
public class IptvCatalogManager {
    private static final Map<String, String> ISO_639 = Arrays.stream(Locale.getISOLanguages())
        .collect(Collectors.toUnmodifiableMap(Function.identity(), key -> Locale.forLanguageTag(key).getISO3Language()));
    private final IptvChannelMapper channels;
    private final IptvSyncLogMapper logs;
    private final IptvCatalogReader reader;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Listing<Channel> page(Query query, int page, int size) {
        long offset = Listing.offset(page, size);
        Assert.notNull(query, "参数错误");
        var languages = codes(query.languages());
        // Keep literal codes. The repository only applies aliases present in the live dictionary.
        var aliases = languages.stream().map(ISO_639::get).filter(Objects::nonNull).distinct().toList();
        var filter = new IptvFilter(optional(query.name()), optional(query.category()), codes(query.countries()),
            languages, aliases);
        long total = channels.countFiltered(filter);
        var items = offset >= total ? List.<Channel>of() : reader.assemble(channels.selectFiltered(filter, offset, size));
        return new Listing<>(total, items);
    }

    public Channel byId(Long id) {
        Assert.isTrue(id != null && id > 0, "参数错误");
        return JSON.parseObject(reader.byId(version(), id), Channel.class);
    }

    public Channel byChannelId(String channelId) {
        Assert.hasText(channelId, "参数错误");
        return JSON.parseObject(reader.byChannelId(version(), channelId), Channel.class);
    }

    public List<Entry> list(Dimension dimension) {
        Assert.notNull(dimension, "参数错误");
        return JSON.parseArray(reader.dictionary(version(), dimension), Entry.class);
    }

    public Totals totals() {
        var row = channels.totals();
        return new Totals(row.channelCount(), row.categoryCount(), row.languageCount(), row.countryCount());
    }

    public List<Distribution> byCategory() {
        return channels.countByCategory().stream().map(IptvCatalogAssembler::distribution).toList();
    }

    public List<Distribution> byCountry() {
        return channels.countByCountry().stream().map(IptvCatalogAssembler::distribution).toList();
    }

    /**
     * A committed revision invalidates both identity indexes and dictionary lists on every node, including a late
     * cache fill from an older transaction. Superseded keys expire after one hour. Never cache uncommitted data.
     */
    private String version() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return null;
        }
        var latest = logs.latestVersion();
        return latest == null ? null : latest.getTaskId() + ":" + latest.getRevision();
    }

    private List<String> codes(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        Assert.isTrue(values.size() <= 300, "参数错误");
        return values.stream().map(code -> {
            Assert.hasText(code, "参数错误");
            Assert.isTrue(code.length() <= 16 && code.indexOf('\0') < 0, "参数错误");
            return code.strip();
        }).distinct().toList();
    }

    private String optional(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        Assert.isTrue(value.length() <= 512 && value.indexOf('\0') < 0, "参数错误");
        return value;
    }
}
