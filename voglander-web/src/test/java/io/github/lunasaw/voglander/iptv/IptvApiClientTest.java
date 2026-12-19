package io.github.lunasaw.voglander.iptv;

import com.alibaba.fastjson2.JSON;
import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvApiClient;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvApiConnectionException;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvApiException;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvApiParseException;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvApiProperties;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvApiTimeoutException;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvApiWrapper;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Category;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Channel;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.CodeName;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Feed;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Logo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IptvApiClientTest {
    private final List<String> calls = new ArrayList<>();
    private final IptvApiProperties config = new IptvApiProperties();
    private HttpServer server;
    private IptvApiClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        config.setEnable(true);
        config.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/api/");
        client = new IptvApiClient(config);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void readsExactlySixMetadataEndpointsAndPreservesLegacyFields() {
        var legacy = new Channel("Test.A", "Test", "CN", List.of("kids"), "https://example.invalid/1", List.of("zh"));
        var current = new Channel("Test.B", "B", "US", List.of(), null, null);
        var feed = new Feed(current.id(), List.of("eng"));
        var logo = new Logo(current.id(), true, "https://example.invalid/2");
        var code = new CodeName("US", "United States");
        respond("channels", 200, JSON.toJSONBytes(List.of(legacy, current)));
        respond("feeds", 200, JSON.toJSONBytes(List.of(feed)));
        respond("logos", 200, JSON.toJSONBytes(List.of(logo)));
        respond("countries", 200, JSON.toJSONBytes(List.of(code)));
        respond("languages", 200, JSON.toJSONBytes(List.of(new CodeName("eng", "English"))));
        respond("categories", 200, JSON.toJSONBytes(List.of()));
        var wrapper = new IptvApiWrapper(client);
        assertThat(wrapper.getChannels().getData()).containsExactly(legacy, current);
        assertThat(wrapper.getFeeds().getData()).containsExactly(feed);
        assertThat(wrapper.getLogos().getData()).containsExactly(logo);
        assertThat(wrapper.getCountries().getData()).containsExactly(code);
        assertThat(wrapper.getLanguages().getData()).extracting(CodeName::code).containsExactly("eng");
        assertThat(wrapper.getCategories().getData()).isEmpty();
        assertThat(calls).containsExactly("channels", "feeds", "logos", "countries", "languages", "categories");
    }

    @Test
    void rejectsInvalidPayloadsAndKeepsErrorsSanitized() {
        respond("channels", 200, JSON.toJSONBytes(List.of(new Channel(null, "secret", "CN", List.of(), null, null))));
        respond("languages", 200, "secret".getBytes());
        respond("categories", 200, JSON.toJSONBytes(List.of(new Category("secret", " "))));
        respond("countries", 200, new byte[16 * 1024 * 1024 + 1]);
        assertThatThrownBy(client::getChannels).isInstanceOf(IptvApiParseException.class)
            .hasMessageContaining("id").hasMessageNotContaining("secret").hasNoCause();
        assertThatThrownBy(client::getLanguages).isInstanceOf(IptvApiParseException.class)
            .hasMessageNotContaining("secret").hasNoCause();
        assertThatThrownBy(client::getCategories).isInstanceOf(IptvApiParseException.class);
        assertThatThrownBy(client::getCountries).isInstanceOf(IptvApiException.class).hasMessage("响应超出限制");
    }

    @Test
    void neverFollowsRedirectsAndReportsHttpFailuresToCaller() {
        respond("channels", 302, new byte[0]);
        respond("categories", 200, JSON.toJSONBytes(List.of()));
        respond("languages", 403, "secret".getBytes());
        respond("countries", 502, "secret".getBytes());
        assertThatThrownBy(client::getChannels).isInstanceOf(IptvApiException.class).hasMessage("HTTP 302");
        var wrapper = new IptvApiWrapper(client);
        assertThat(wrapper.getLanguages().getCode()).isEqualTo(403);
        var result = wrapper.getCountries();
        assertThat(result.getCode()).isEqualTo(502);
        assertThat(result.getMessage()).isEqualTo("HTTP 502");
        assertThat(result.getData()).isNull();
        assertThat(calls).containsExactly("channels", "languages", "countries");
    }

    @Test
    void classifiesTimeoutAndConnectionErrors() {
        var release = new CountDownLatch(1);
        server.createContext("/api/channels.json", exchange -> {
            try {
                release.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        config.setTimeout(120);
        var bounded = new IptvApiClient(config);
        try {
            assertThatThrownBy(bounded::getChannels).isInstanceOf(IptvApiTimeoutException.class).hasNoCause();
        } finally {
            release.countDown();
        }
        server.stop(0);
        assertThatThrownBy(client::getCountries).isInstanceOf(IptvApiConnectionException.class).hasNoCause();
    }

    @Test
    void validatesEnabledConfigurationBeforeAnyNetworkCall() {
        var defaults = new IptvApiProperties();
        assertThat(defaults.isEnable()).isFalse();
        assertThat(defaults.getBaseUrl()).isEqualTo("https://iptv-org.github.io/api");
        assertThat(defaults.getTimeout()).isEqualTo(30000);
        assertThat(defaults.getRetryTimes()).isEqualTo(3);
        assertThat(defaults.getRetryDelayMs()).isEqualTo(5000);
        assertThat(defaults.getSyncMode()).isEqualTo("incremental");
        assertThat(defaults.getSyncCron()).isEqualTo("0 0 2 * * ?");
        for (String url : List.of("file:///tmp/secret", "https://name@host", "https://host?q=secret", "https://host#x")) {
            config.setBaseUrl(url);
            assertThatThrownBy(config::validate).isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("secret");
        }
        config.setBaseUrl(defaults.getBaseUrl());
        config.setRetryTimes(4);
        assertThatThrownBy(config::validate).isInstanceOf(IllegalArgumentException.class);
        config.setRetryTimes(0);
        config.setSyncMode("bad");
        assertThatThrownBy(config::validate).isInstanceOf(IllegalArgumentException.class);
        config.setSyncMode("full");
        config.setTimeout(0);
        assertThatThrownBy(config::validate).isInstanceOf(IllegalArgumentException.class);
        config.setTimeout(30);
        config.setSyncCron("bad");
        assertThatThrownBy(config::validate).isInstanceOf(IllegalArgumentException.class);
        assertThat(calls).isEmpty();
    }

    private void respond(String endpoint, int status, byte[] data) {
        server.createContext("/api/" + endpoint + ".json", exchange -> {
            calls.add(endpoint);
            if (status == 302) {
                exchange.getResponseHeaders().add("Location", "/api/categories.json");
            }
            exchange.sendResponseHeaders(status, data.length);
            try (exchange) {
                exchange.getResponseBody().write(data);
            }
        });
    }
}
