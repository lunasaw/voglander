package io.github.lunasaw.voglander.manager.manager.iptv;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.baomidou.mybatisplus.extension.service.IService;
import io.github.lunasaw.voglander.manager.assembler.IptvCatalogAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Channel;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Dimension;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Entry;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Change;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Claim;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Detail;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Mode;
import io.github.lunasaw.voglander.manager.service.impl.IptvCategoryServiceImpl;
import io.github.lunasaw.voglander.manager.service.impl.IptvChannelServiceImpl;
import io.github.lunasaw.voglander.manager.service.impl.IptvCountryServiceImpl;
import io.github.lunasaw.voglander.manager.service.impl.IptvLanguageServiceImpl;
import io.github.lunasaw.voglander.repository.domain.iptv.IptvLink;
import io.github.lunasaw.voglander.repository.entity.IptvCategoryDO;
import io.github.lunasaw.voglander.repository.entity.IptvChannelDO;
import io.github.lunasaw.voglander.repository.entity.IptvCountryDO;
import io.github.lunasaw.voglander.repository.entity.IptvDictionaryDO;
import io.github.lunasaw.voglander.repository.entity.IptvLanguageDO;
import io.github.lunasaw.voglander.repository.mapper.IptvChannelMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.Assert;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;

import static io.github.lunasaw.voglander.manager.manager.iptv.IptvCatalogReader.BATCH;

/** Each independently validated group commits its rows, links, counters and version in one transaction. */
@Slf4j
@Component
@RequiredArgsConstructor
public class IptvSyncManager {
    private final IptvSyncLogManager logs;
    private final IptvCatalogReader reader;
    private final IptvChannelMapper mapper;
    private final IptvChannelServiceImpl channels;
    private final IptvCategoryServiceImpl categories;
    private final IptvLanguageServiceImpl languages;
    private final IptvCountryServiceImpl countries;

    @Transactional(rollbackFor = Exception.class)
    public Change channels(Claim claim, List<Channel> input, List<Detail> details) {
        Assert.notEmpty(input, "频道快照不能为空");
        var keys = new HashSet<String>();
        for (Channel row : input) {
            Assert.hasText(row.channelId(), "频道标识不能为空");
            Assert.hasText(row.name(), "频道名不能为空");
            Assert.hasText(row.countryCode(), "频道国家不能为空");
            Assert.isTrue(keys.add(row.channelId()), "重复频道");
        }
        logs.enter(claim);
        boolean full = claim.mode() == Mode.FULL;
        if (full) {
            mapper.clearCategoryLinks(claim.executionId());
            mapper.clearLanguageLinks(claim.executionId());
            mapper.clearChannels(claim.executionId());
        }
        var now = LocalDateTime.now(IptvSync.ZONE).truncatedTo(ChronoUnit.MILLIS);
        int added = 0;
        int updated = 0;
        for (int i = 0; i < input.size(); i += BATCH) {
            List<Channel> batch = input.subList(i, Math.min(input.size(), i + BATCH));
            Change delta = mergeChannels(batch, full, now);
            added += delta.added();
            updated += delta.updated();
        }
        if (full) {
            verifyCount("channels", input.size(), channels.count());
        }
        return record(claim, "channels", new Change(added, updated, input.size() - added - updated), details);
    }

    private Change mergeChannels(List<Channel> batch, boolean full, LocalDateTime now) {
        Map<String, Channel> existing = full ? Map.of() : load(batch);
        var inserts = new ArrayList<IptvChannelDO>();
        var updates = new ArrayList<IptvChannelDO>();
        var changed = new ArrayList<String>();
        var categoryLinks = new ArrayList<IptvLink>();
        var languageLinks = new ArrayList<IptvLink>();
        for (Channel row : batch) {
            Channel old = existing.get(row.channelId());
            if (old == null) {
                inserts.add(IptvCatalogAssembler.toRow(row, null, now));
            } else if (unchanged(row, old)) {
                continue;
            } else {
                updates.add(IptvCatalogAssembler.toRow(row, old, now));
                changed.add(row.channelId());
            }
            for (String category : row.categoryIds()) {
                categoryLinks.add(new IptvLink(row.channelId(), category));
            }
            for (String language : row.languageCodes()) {
                languageLinks.add(new IptvLink(row.channelId(), language));
            }
        }
        persist(channels, inserts, updates);
        if (!changed.isEmpty()) {
            mapper.deleteCategories(changed);
            mapper.deleteLanguages(changed);
        }
        saveLinks(categoryLinks, mapper::insertCategories);
        saveLinks(languageLinks, mapper::insertLanguages);
        return new Change(inserts.size(), updates.size(), batch.size() - inserts.size() - updates.size());
    }

    private boolean unchanged(Channel row, Channel old) {
        return row.name().equals(old.name()) && row.countryCode().equals(old.countryCode())
            && Objects.equals(row.logo(), old.logo()) && row.categoryIds().equals(old.categoryIds())
            && row.languageCodes().equals(old.languageCodes());
    }

    private Map<String, Channel> load(List<Channel> batch) {
        var keys = batch.stream().map(Channel::channelId).toList();
        var rows = channels.list(new LambdaQueryWrapper<IptvChannelDO>().in(IptvChannelDO::getChannelId, keys));
        return reader.assemble(rows).stream().collect(Collectors.toMap(Channel::channelId, Function.identity()));
    }

    private void saveLinks(List<IptvLink> links, ToIntFunction<List<IptvLink>> insert) {
        // Two bound values per link, including when SQLite uses its legacy 999-parameter limit.
        for (int i = 0; i < links.size(); i += 450) {
            var batch = links.subList(i, Math.min(i + 450, links.size()));
            Assert.state(insert.applyAsInt(batch) == batch.size(), "频道关联写入不完整");
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public Change dictionary(Claim claim, Dimension dimension, List<Entry> input, List<Detail> details) {
        Assert.notEmpty(input, "字典快照不能为空");
        var keys = new HashSet<String>();
        for (Entry item : input) {
            Assert.hasText(item.code(), "字典键不能为空");
            Assert.hasText(item.name(), "字典名称不能为空");
            Assert.isTrue(keys.add(item.code()), "重复字典项");
        }
        logs.enter(claim);
        Change change = switch (dimension) {
            case CATEGORY -> mergeDictionary(claim, input, categories, IptvCategoryDO::new,
                IptvCategoryDO::getCode, mapper::clearCategories);
            case LANGUAGE -> mergeDictionary(claim, input, languages, IptvLanguageDO::new,
                IptvLanguageDO::getCode, mapper::clearLanguages);
            case COUNTRY -> mergeDictionary(claim, input, countries, IptvCountryDO::new,
                IptvCountryDO::getCode, mapper::clearCountries);
        };
        return record(claim, dimension.endpoint(), change, details);
    }

    private <T extends IptvDictionaryDO> Change mergeDictionary(Claim claim, List<Entry> input, IService<T> store,
                                                              Supplier<T> factory, SFunction<T, String> code,
                                                              Consumer<String> clear) {
        Map<String, T> existing = new HashMap<>();
        if (claim.mode() == Mode.FULL) {
            clear.accept(claim.executionId());
        } else {
            for (int i = 0; i < input.size(); i += BATCH) {
                var keys = input.subList(i, Math.min(i + BATCH, input.size())).stream().map(Entry::code).toList();
                for (T row : store.list(new LambdaQueryWrapper<T>().in(code, keys))) {
                    existing.put(row.getCode(), row);
                }
            }
        }
        var inserts = new ArrayList<T>();
        var updates = new ArrayList<T>();
        for (Entry entry : input) {
            T row = existing.get(entry.code());
            if (row == null) {
                row = factory.get();
                row.setCode(entry.code());
                row.setName(entry.name());
                inserts.add(row);
            } else if (!row.getName().equals(entry.name())) {
                row.setName(entry.name());
                updates.add(row);
            }
        }
        persist(store, inserts, updates);
        if (claim.mode() == Mode.FULL) {
            verifyCount("dictionary", input.size(), store.count());
        }
        return new Change(inserts.size(), updates.size(), input.size() - inserts.size() - updates.size());
    }

    private void verifyCount(String group, int expected, long stored) {
        if (expected != stored) {
            log.warn("IPTV 全量同步数量不一致 group={}, expected={}, stored={}", group, expected, stored);
            throw new IllegalStateException("重建记录数量不一致");
        }
    }

    private <T> void persist(IService<T> store, List<T> inserts, List<T> updates) {
        if (!inserts.isEmpty()) {
            Assert.state(store.saveBatch(inserts, BATCH), "批量新增失败");
        }
        if (!updates.isEmpty()) {
            Assert.state(store.updateBatchById(updates, BATCH), "批量更新失败");
        }
    }

    private Change record(Claim claim, String endpoint, Change change, List<Detail> details) {
        Detail target = details.stream().filter(item -> endpoint.equals(item.getEndpoint())).findFirst().orElseThrow();
        target.record(change);
        logs.progress(claim, details, change.added() > 0 || change.updated() > 0);
        return change;
    }
}
