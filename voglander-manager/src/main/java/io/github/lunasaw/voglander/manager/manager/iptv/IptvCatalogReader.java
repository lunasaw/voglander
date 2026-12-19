package io.github.lunasaw.voglander.manager.manager.iptv;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.github.lunasaw.voglander.common.constant.CacheConstants;
import io.github.lunasaw.voglander.manager.assembler.IptvCatalogAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Channel;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Dimension;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Entry;
import io.github.lunasaw.voglander.repository.domain.iptv.IptvLink;
import io.github.lunasaw.voglander.repository.entity.IptvChannelDO;
import io.github.lunasaw.voglander.repository.entity.IptvDictionaryDO;
import io.github.lunasaw.voglander.repository.mapper.IptvCategoryMapper;
import io.github.lunasaw.voglander.repository.mapper.IptvChannelMapper;
import io.github.lunasaw.voglander.repository.mapper.IptvCountryMapper;
import io.github.lunasaw.voglander.repository.mapper.IptvLanguageMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
@RequiredArgsConstructor
class IptvCatalogReader {
    static final int BATCH = 500;
    private final IptvChannelMapper channels;
    private final IptvCategoryMapper categories;
    private final IptvLanguageMapper languages;
    private final IptvCountryMapper countries;

    @Cacheable(cacheNames = CacheConstants.IPTV_CATALOG, key = "#version + ':id:' + #id",
        condition = "#version != null", unless = "#result == null")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public String byId(String version, Long id) {
        return single(channels.selectById(id));
    }

    @Cacheable(cacheNames = CacheConstants.IPTV_CATALOG, key = "#version + ':channel:' + #channelId",
        condition = "#version != null", unless = "#result == null")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public String byChannelId(String version, String channelId) {
        return single(channels.selectOne(new LambdaQueryWrapper<IptvChannelDO>().eq(IptvChannelDO::getChannelId, channelId)));
    }

    private String single(IptvChannelDO row) {
        return row == null ? null : JSON.toJSONString(assemble(List.of(row)).get(0));
    }

    @Cacheable(cacheNames = CacheConstants.IPTV_CATALOG, key = "#version + ':list:' + #dimension",
        condition = "#version != null")
    public String dictionary(String version, Dimension dimension) {
        List<? extends IptvDictionaryDO> rows = switch (dimension) {
            case CATEGORY -> categories.selectList(null);
            case LANGUAGE -> languages.selectList(null);
            case COUNTRY -> countries.selectList(null);
        };
        Comparator<Entry> order = dimension == Dimension.CATEGORY
            ? Comparator.comparing(Entry::name).thenComparing(Entry::code) : Comparator.comparing(Entry::code);
        return JSON.toJSONString(rows.stream().map(IptvCatalogAssembler::entry).sorted(order).toList());
    }

    List<Channel> assemble(List<IptvChannelDO> rows) {
        Map<String, List<String>> categoryMap = new HashMap<>();
        Map<String, List<String>> languageMap = new HashMap<>();
        for (int i = 0; i < rows.size(); i += BATCH) {
            var keys = rows.subList(i, Math.min(i + BATCH, rows.size())).stream().map(IptvChannelDO::getChannelId).toList();
            collect(channels.selectCategories(keys), categoryMap);
            collect(channels.selectLanguages(keys), languageMap);
        }
        return rows.stream().map(row -> IptvCatalogAssembler.channel(row,
            categoryMap.getOrDefault(row.getChannelId(), List.of()), languageMap.getOrDefault(row.getChannelId(), List.of())))
            .toList();
    }

    private void collect(List<IptvLink> links, Map<String, List<String>> target) {
        for (IptvLink link : links) {
            target.computeIfAbsent(link.channelId(), key -> new ArrayList<>()).add(link.code());
        }
    }
}
