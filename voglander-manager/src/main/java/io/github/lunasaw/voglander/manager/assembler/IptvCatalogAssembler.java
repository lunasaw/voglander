package io.github.lunasaw.voglander.manager.assembler;

import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Channel;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Distribution;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Entry;
import io.github.lunasaw.voglander.repository.domain.iptv.IptvCount;
import io.github.lunasaw.voglander.repository.entity.IptvChannelDO;
import io.github.lunasaw.voglander.repository.entity.IptvDictionaryDO;

import java.time.LocalDateTime;
import java.util.List;

public final class IptvCatalogAssembler {
    private IptvCatalogAssembler() {}

    public static Channel channel(IptvChannelDO row, List<String> categories, List<String> languages) {
        return new Channel(row.getId(), row.getChannelId(), row.getName(), row.getLogo(), row.getCountryCode(),
            categories, languages, row.getCreateTime(), row.getUpdateTime());
    }

    public static IptvChannelDO toRow(Channel input, Channel existing, LocalDateTime now) {
        var row = new IptvChannelDO();
        row.setId(existing == null ? null : existing.id());
        row.setChannelId(input.channelId());
        row.setName(input.name());
        row.setLogo(input.logo());
        row.setCountryCode(input.countryCode());
        row.setCreateTime(existing == null ? now : existing.createTime());
        row.setUpdateTime(now);
        return row;
    }

    public static Entry entry(IptvDictionaryDO row) {
        return new Entry(row.getId(), row.getCode(), row.getName());
    }

    public static Distribution distribution(IptvCount row) {
        return new Distribution(row.code(), row.name(), row.channelCount());
    }
}
