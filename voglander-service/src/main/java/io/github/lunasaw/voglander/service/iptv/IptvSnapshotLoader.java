package io.github.lunasaw.voglander.service.iptv;

import com.luna.common.dto.ResultDTO;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvApiProperties;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvApiWrapper;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Channel;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Dimension;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Entry;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Detail;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** Fetch and validate all six documents before starting the first catalogue transaction. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "iptv.api.enable", havingValue = "true")
public class IptvSnapshotLoader {
    private final IptvApiProperties config;
    private final IptvApiWrapper api;

    /** Check the reservation and unexpired lease before asking the kernel to renew its claim token. */
    public record Attempt(LongTaskContext context, BooleanSupplier owner) {
        void checkpoint() {
            context.cancellationToken().throwIfCancellationRequested();
            if (Thread.currentThread().isInterrupted() || context.attempt() != 1
                || !owner.getAsBoolean() || !context.heartbeat()) {
                throw new IllegalStateException("同步执行已失效");
            }
        }
    }

    public static final class Snapshot {
        private final Map<String, Detail> details = new LinkedHashMap<>();
        private final Map<Dimension, List<Entry>> dictionaries = new EnumMap<>(Dimension.class);
        private List<Channel> channels = List.of();

        public Detail detail(String endpoint) {
            return details.computeIfAbsent(endpoint, Detail::new);
        }

        public List<Detail> details() {
            return List.copyOf(details.values());
        }

        public List<Entry> dictionary(Dimension dimension) {
            return dictionaries.get(dimension);
        }

        public List<Channel> channels() {
            return channels;
        }

        public boolean failed() {
            return details.values().stream().anyMatch(detail -> "FAILED".equals(detail.getStatus()));
        }

        private Set<String> codes(Dimension dimension) {
            return dictionary(dimension).stream().map(Entry::code).collect(Collectors.toSet());
        }
    }

    public Snapshot load(Attempt attempt) {
        var result = new Snapshot();
        var channels = result.detail("channels");
        var feeds = result.detail("feeds");
        var logos = result.detail("logos");
        var rows = unique(request(attempt, channels, api::getChannels), IptvMetadata.Channel::id, channels);
        boolean inlineLanguages = !rows.isEmpty() && rows.values().stream().allMatch(row -> row.languages() != null);
        boolean inlineLogos = !rows.isEmpty() && rows.values().stream().allMatch(row -> row.logo() != null);
        var languages = request(attempt, feeds, api::getFeeds, inlineLanguages);
        var images = request(attempt, logos, api::getLogos, inlineLogos);
        var categories = result.detail("categories");
        result.dictionaries.put(Dimension.CATEGORY, dictionary(request(attempt, categories, api::getCategories),
            row -> new Entry(null, row.id(), row.name()), categories));
        var languageCodes = result.detail("languages");
        result.dictionaries.put(Dimension.LANGUAGE, dictionary(request(attempt, languageCodes, api::getLanguages),
            row -> new Entry(null, row.code(), row.name()), languageCodes));
        var countries = result.detail("countries");
        result.dictionaries.put(Dimension.COUNTRY, dictionary(request(attempt, countries, api::getCountries),
            row -> new Entry(null, row.code(), row.name()), countries));
        if (!rows.isEmpty()) {
            if ("FAILED".equals(feeds.getStatus()) || "FAILED".equals(logos.getStatus())) {
                channels.fail("频道关联数据不可用");
            } else {
                result.channels = join(rows, languages, images, result);
            }
        }
        return result;
    }

    private <T> List<T> request(Attempt attempt, Detail detail, Supplier<ResultDTO<List<T>>> request) {
        return request(attempt, detail, request, false);
    }

    private <T> List<T> request(Attempt attempt, Detail detail, Supplier<ResultDTO<List<T>>> request,
                                boolean completeInlineValues) {
        long start = System.nanoTime();
        try {
            while (true) {
                attempt.checkpoint();
                ResultDTO<List<T>> response = request.get();
                if (response.isSuccess()) {
                    if (response.getData() == null || response.getData().isEmpty()) {
                        detail.fail("响应为空，保留原数据");
                        return List.of();
                    }
                    detail.setStatus("SUCCESS");
                    detail.setCount(response.getData().size());
                    return response.getData();
                }
                int code = response.getCode();
                if (code == 404 && completeInlineValues) {
                    detail.setStatus("SKIPPED");
                    return List.of();
                }
                if (code < 500 || code > 599 || detail.getRetries() >= config.getRetryTimes()) {
                    if (code == -3 && response.getMessage().startsWith("字段")) {
                        detail.setMissingCount(1);
                    }
                    detail.fail(response.getMessage());
                    return List.of();
                }
                // A slow 5xx plus the configured backoff can span the whole execution lease.
                // Renew while the current claim is valid. The next request checks ownership again.
                attempt.checkpoint();
                waitForRetry(attempt);
                detail.setRetries(detail.getRetries() + 1);
            }
        } finally {
            detail.setElapsedMs(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        }
    }

    private void waitForRetry(Attempt attempt) {
        try {
            for (int ms = config.getRetryDelayMs(); ms > 0; ms -= 500) {
                attempt.context().cancellationToken().throwIfCancellationRequested();
                TimeUnit.MILLISECONDS.sleep(Math.min(500, ms));
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("同步等待已中断");
        }
    }

    private <T> List<Entry> dictionary(List<T> input, Function<T, Entry> convert, Detail detail) {
        var entries = input.stream().map(convert).toList();
        return List.copyOf(unique(entries, Entry::code, detail).values());
    }

    private <T> Map<String, T> unique(List<T> values, Function<T, String> key, Detail detail) {
        Map<String, T> result = new LinkedHashMap<>();
        for (T value : values) {
            T previous = result.putIfAbsent(key.apply(value), value);
            if (previous != null) {
                duplicate(detail);
                if (!value.equals(previous)) {
                    detail.fail("上游键存在冲突");
                    return Map.of();
                }
            }
        }
        return result;
    }

    private List<Channel> join(Map<String, IptvMetadata.Channel> channels, List<IptvMetadata.Feed> feeds,
                               List<IptvMetadata.Logo> logos, Snapshot result) {
        var feedDetail = result.detail("feeds");
        var logoDetail = result.detail("logos");
        var channelDetail = result.detail("channels");
        var languages = new HashMap<String, Set<String>>();
        var images = new HashMap<String, String>();
        Set<String> knownLanguages = result.codes(Dimension.LANGUAGE);
        for (var feed : feeds) {
            if (!channels.containsKey(feed.channel())) {
                orphan(feedDetail);
                continue;
            }
            var codes = languages.computeIfAbsent(feed.channel(), key -> new TreeSet<>());
            for (String language : feed.languages()) {
                if (!codes.add(language)) {
                    duplicate(feedDetail);
                }
                if (!knownLanguages.isEmpty() && !knownLanguages.contains(language)) {
                    orphan(feedDetail);
                }
            }
        }
        for (var logo : logos) {
            if (!channels.containsKey(logo.channel())) {
                orphan(logoDetail);
            } else if (logo.inUse()) {
                images.merge(logo.channel(), logo.url(), (left, right) -> {
                    duplicate(logoDetail);
                    return left.compareTo(right) <= 0 ? left : right;
                });
            }
        }
        var rows = new ArrayList<Channel>(channels.size());
        Set<String> categories = result.codes(Dimension.CATEGORY);
        Set<String> countries = result.codes(Dimension.COUNTRY);
        for (var row : channels.values()) {
            var categoryIds = normalized(row.categories(), channelDetail);
            if (!categories.isEmpty()) {
                categoryIds.stream().filter(code -> !categories.contains(code)).forEach(code -> orphan(channelDetail));
            }
            if (!countries.isEmpty() && !countries.contains(row.country())) {
                orphan(channelDetail);
            }
            var languageCodes = "SKIPPED".equals(feedDetail.getStatus()) ? normalized(row.languages(), channelDetail)
                : List.copyOf(languages.getOrDefault(row.id(), Set.of()));
            var logo = "SKIPPED".equals(logoDetail.getStatus()) ? row.logo() : images.get(row.id());
            if (languageCodes.isEmpty()) {
                feedDetail.setMissingCount(feedDetail.getMissingCount() + 1);
            }
            if (logo == null) {
                logoDetail.setMissingCount(logoDetail.getMissingCount() + 1);
            }
            rows.add(Channel.input(row.id(), row.name(), logo, row.country(), categoryIds, languageCodes));
        }
        return rows;
    }

    private List<String> normalized(List<String> values, Detail detail) {
        var unique = new TreeSet<>(values);
        detail.setDuplicateCount(detail.getDuplicateCount() + values.size() - unique.size());
        return List.copyOf(unique);
    }

    private void duplicate(Detail detail) {
        detail.setDuplicateCount(detail.getDuplicateCount() + 1);
    }

    private void orphan(Detail detail) {
        detail.setOrphanCount(detail.getOrphanCount() + 1);
    }
}
