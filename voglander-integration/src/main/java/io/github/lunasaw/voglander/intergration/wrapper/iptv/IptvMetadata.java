package io.github.lunasaw.voglander.intergration.wrapper.iptv;

import com.alibaba.fastjson2.annotation.JSONField;

import java.util.List;

/** Upstream metadata only. A missing legacy languages field differs from a present empty array. */
public final class IptvMetadata {
    private IptvMetadata() {}

    public record Channel(String id, String name, String country, List<String> categories, String logo, List<String> languages) {}
    public record Feed(String channel, List<String> languages) {}
    public record Logo(String channel, @JSONField(name = "in_use") Boolean inUse, String url) {}
    public record Category(String id, String name) {}
    public record CodeName(String code, String name) {}
}
