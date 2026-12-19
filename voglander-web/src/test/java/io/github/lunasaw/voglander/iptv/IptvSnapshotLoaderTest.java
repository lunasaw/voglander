package io.github.lunasaw.voglander.iptv;

import com.luna.common.dto.ResultDTOUtils;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.client.service.task.TaskCancellationToken;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvApiProperties;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvApiWrapper;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Category;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Channel;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.CodeName;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Feed;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Logo;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvCatalog.Dimension;
import io.github.lunasaw.voglander.manager.domaon.dto.iptv.IptvSync.Detail;
import io.github.lunasaw.voglander.service.iptv.IptvSnapshotLoader;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class IptvSnapshotLoaderTest {
    private final IptvApiWrapper remote = mock(IptvApiWrapper.class);
    private final LongTaskContext context = mock(LongTaskContext.class);
    private final IptvSnapshotLoader.Attempt attempt = new IptvSnapshotLoader.Attempt(context, () -> true);
    private final IptvApiProperties config = new IptvApiProperties();
    private final IptvSnapshotLoader loader = new IptvSnapshotLoader(config, remote);
    private final Channel current = new Channel("A", "Alpha", "CN", List.of("news", "news"), null, null);

    @BeforeEach
    void setUp() {
        config.setRetryDelayMs(1);
        when(context.cancellationToken()).thenReturn(mock(TaskCancellationToken.class));
        when(context.attempt()).thenReturn(1);
        when(context.heartbeat()).thenReturn(true);
        when(remote.getChannels()).thenReturn(ResultDTOUtils.success(List.of(current, current,
            new Channel("B", "Beta", "CN", List.of(), null, null))));
        when(remote.getFeeds()).thenReturn(ResultDTOUtils.success(List.of(
            new Feed("A", List.of("zho", "eng")), new Feed("A", List.of("eng", "missing")),
            new Feed("orphan", List.of("eng")))));
        when(remote.getLogos()).thenReturn(ResultDTOUtils.success(List.of(
            new Logo("A", false, "https://example.invalid/a"), new Logo("A", true, "https://example.invalid/c"),
            new Logo("A", true, "https://example.invalid/b"), new Logo("orphan", true, "https://example.invalid/d"))));
        when(remote.getCountries()).thenReturn(ResultDTOUtils.success(List.of(new CodeName("CN", "中国"))));
        when(remote.getLanguages()).thenReturn(ResultDTOUtils.success(List.of(
            new CodeName("zho", "中文"), new CodeName("eng", "英文"))));
        when(remote.getCategories()).thenReturn(ResultDTOUtils.success(List.of(
            new Category("news", "新闻"), new Category("news", "新闻"))));
    }

    @Test
    void resolvesMultiValueFeedsDeterministicallyAndPreservesUnknownCodes() {
        var result = loader.load(attempt);
        assertThat(result.channels()).hasSize(2);
        var first = result.channels().get(0);
        assertThat(first.logo()).isEqualTo("https://example.invalid/b");
        assertThat(first.categoryIds()).containsExactly("news");
        assertThat(first.languageCodes()).containsExactly("eng", "missing", "zho");
        assertThat(result.channels().get(1).languageCodes()).isEmpty();
        assertThat(result.channels().get(1).logo()).isNull();
        assertThat(result.dictionary(Dimension.CATEGORY)).hasSize(1);
        assertThat(result.details()).hasSize(6).extracting(Detail::getStatus).containsOnly("SUCCESS");
        assertThat(result.detail("feeds").getOrphanCount()).isEqualTo(2);
        assertThat(result.detail("logos").getOrphanCount()).isEqualTo(1);
        assertThat(result.detail("channels").getDuplicateCount()).isEqualTo(2);
        assertThat(result.detail("categories").getDuplicateCount()).isEqualTo(1);
    }

    @Test
    void acceptsOnlyCompleteInlineValuesWhenAssociationsAreExplicitlyUnavailable() {
        var inline = new Channel("legacy", "Legacy", "CN", List.of("news"), "https://example.invalid/a", List.of("zh"));
        when(remote.getChannels()).thenReturn(ResultDTOUtils.success(List.of(inline)));
        when(remote.getFeeds()).thenReturn(ResultDTOUtils.failure(404, "HTTP 404", null));
        when(remote.getLogos()).thenReturn(ResultDTOUtils.failure(404, "HTTP 404", null));
        var old = loader.load(attempt);
        assertThat(old.channels()).hasSize(1);
        assertThat(old.channels().get(0).logo()).isEqualTo(inline.logo());
        assertThat(old.channels().get(0).languageCodes()).containsExactly("zh");
        assertThat(old.detail("feeds").getStatus()).isEqualTo("SKIPPED");
        assertThat(old.detail("logos").getStatus()).isEqualTo("SKIPPED");
        when(remote.getChannels()).thenReturn(ResultDTOUtils.success(List.of(inline, current)));
        var mixed = loader.load(attempt);
        assertThat(mixed.channels()).isEmpty();
        assertThat(mixed.detail("channels").getStatus()).isEqualTo("FAILED");
        verify(remote, times(2)).getLogos();
    }

    @Test
    void retriesOnlyServerErrorsAndKeepsIndependentDictionariesAvailable() {
        when(remote.getFeeds()).thenReturn(ResultDTOUtils.failure(502, "HTTP 502", null));
        when(remote.getCategories()).thenReturn(ResultDTOUtils.failure(503, "HTTP 503", null))
            .thenReturn(ResultDTOUtils.success(List.of(new Category("edu", "教育"))));
        when(remote.getCountries()).thenReturn(ResultDTOUtils.failure(403, "HTTP 403", null));
        var result = loader.load(attempt);
        assertThat(result.channels()).isEmpty();
        assertThat(result.dictionary(Dimension.LANGUAGE)).hasSize(2);
        assertThat(result.dictionary(Dimension.CATEGORY)).hasSize(1);
        assertThat(result.dictionary(Dimension.COUNTRY)).isEmpty();
        assertThat(result.detail("feeds").getRetries()).isEqualTo(3);
        assertThat(result.detail("categories").getRetries()).isEqualTo(1);
        verify(remote, times(4)).getFeeds();
        verify(remote, times(2)).getCategories();
        verify(remote).getCountries();
    }

    @Test
    void rejectsConflictingKeysAndAnomalousEmptyGroups() {
        when(remote.getChannels()).thenReturn(ResultDTOUtils.success(List.of(current,
            new Channel("A", "Other", "CN", List.of(), null, null))));
        when(remote.getLanguages()).thenReturn(ResultDTOUtils.success(List.of()));
        when(remote.getCategories()).thenReturn(ResultDTOUtils.success(List.of(
            new Category("news", "新闻"), new Category("news", "冲突"))));
        var result = loader.load(attempt);
        assertThat(result.channels()).isEmpty();
        assertThat(result.dictionary(Dimension.LANGUAGE)).isEmpty();
        assertThat(result.dictionary(Dimension.CATEGORY)).isEmpty();
        assertThat(result.detail("categories").getStatus()).isEqualTo("FAILED");
        assertThat(result.detail("channels").getDuplicateCount()).isPositive();
        assertThat(result.detail("languages").getStatus()).isEqualTo("FAILED");
    }

    @Test
    void abortsImmediatelyWhenOwnershipIsLost() {
        when(context.heartbeat()).thenReturn(false);
        assertThatThrownBy(() -> loader.load(attempt)).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(remote);
    }

    @Test
    void refusesToHeartbeatAnExpiredOrReassignedExecution() {
        var expired = new IptvSnapshotLoader.Attempt(context, () -> false);
        assertThatThrownBy(() -> loader.load(expired)).isInstanceOf(IllegalStateException.class);
        when(context.attempt()).thenReturn(2);
        assertThatThrownBy(() -> loader.load(attempt)).isInstanceOf(IllegalStateException.class);
        verify(context, never()).heartbeat();
        verifyNoInteractions(remote);
    }

    @Test
    void renewsBeforeBackoffAndRechecksBeforeRetryingASlowServerFailure() {
        var calls = new ArrayList<String>();
        when(context.heartbeat()).thenAnswer(call -> calls.add("renew"));
        when(remote.getChannels()).thenAnswer(call -> {
            calls.add("503");
            return ResultDTOUtils.failure(503, "HTTP 503", null);
        }).thenAnswer(call -> {
            calls.add("retry");
            return ResultDTOUtils.success(List.of(current));
        });
        var result = loader.load(attempt);
        assertThat(result.detail("channels").getRetries()).isOne();
        assertThat(calls).startsWith("renew", "503", "renew", "renew", "retry");
    }

    @Test
    void interruptedBackoffStopsBeforeSecondRequest() {
        when(remote.getChannels()).thenAnswer(call -> {
            Thread.currentThread().interrupt();
            return ResultDTOUtils.failure(503, "HTTP 503", null);
        });
        try {
            assertThatThrownBy(() -> loader.load(attempt)).isInstanceOf(IllegalStateException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            verify(remote).getChannels();
        } finally {
            Thread.interrupted();
        }
    }
}
