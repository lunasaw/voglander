package io.github.lunasaw.voglander.intergration.wrapper.iptv;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Category;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Channel;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.CodeName;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Feed;
import io.github.lunasaw.voglander.intergration.wrapper.iptv.IptvMetadata.Logo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.NoOpResponseErrorHandler;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.concurrent.TimeUnit;

/** Reads six fixed documents. No source URI or link from the documents is ever dereferenced. */
@Slf4j
@Component
@ConditionalOnProperty(name = "iptv.api.enable", havingValue = "true")
public class IptvApiClient {
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final int MAX_ROWS = 100000;
    private final String prefix;
    private final RestTemplate http;
    private final int timeout;

    public IptvApiClient(IptvApiProperties config) {
        config.validate();
        prefix = config.getBaseUrl().endsWith("/") ? config.getBaseUrl() : config.getBaseUrl() + "/";
        timeout = config.getTimeout();
        var factory = new SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(HttpURLConnection connection, String method) throws IOException {
                super.prepareConnection(connection, method);
                connection.setInstanceFollowRedirects(false);
            }
        };
        factory.setConnectTimeout(timeout);
        factory.setReadTimeout(timeout);
        http = new RestTemplate(factory);
        http.setErrorHandler(new NoOpResponseErrorHandler());
    }

    public List<Channel> getChannels() {
        return fetch("channels", row -> new Channel(text(row, "id", 191), text(row, "name", 512),
            text(row, "country", 16), keys(row, "categories", 96), row.get("logo") == null ? null : link(row, "logo"),
            row.get("languages") == null ? null : keys(row, "languages", 16)));
    }

    public List<Feed> getFeeds() {
        return fetch("feeds", row -> new Feed(text(row, "channel", 191), keys(row, "languages", 16)));
    }

    public List<Logo> getLogos() {
        return fetch("logos", row -> {
            if (!(row.get("in_use") instanceof Boolean inUse)) {
                throw new IptvApiParseException("in_use");
            }
            return new Logo(text(row, "channel", 191), inUse, link(row, "url"));
        });
    }

    public List<Category> getCategories() {
        return fetch("categories", row -> new Category(text(row, "id", 96), text(row, "name", 512)));
    }

    public List<CodeName> getLanguages() {
        return fetch("languages", this::codeName);
    }

    public List<CodeName> getCountries() {
        return fetch("countries", this::codeName);
    }

    private CodeName codeName(JSONObject row) {
        return new CodeName(text(row, "code", 16), text(row, "name", 512));
    }

    private <T> List<T> fetch(String endpoint, Function<JSONObject, T> convert) {
        long start = System.nanoTime();
        log.info("读取 IPTV 目录 endpoint={}", endpoint);
        try {
            byte[] data = download(URI.create(prefix + endpoint + ".json"), start);
            List<T> rows = parse(data, convert);
            log.info("IPTV 请求成功 endpoint={}, count={}, elapsedMs={}", endpoint, rows.size(), elapsed(start));
            return rows;
        } catch (IptvApiException ex) {
            log.error("IPTV 请求失败 endpoint={}, code={}, elapsedMs={}", endpoint, ex.getCode(), elapsed(start), ex);
            throw ex;
        }
    }

    private byte[] download(URI uri, long start) {
        try {
            return http.execute(uri, HttpMethod.GET, null, response -> read(response, start));
        } catch (IptvApiException ex) {
            throw ex;
        } catch (ResourceAccessException ex) {
            if (ex.getMostSpecificCause() instanceof SocketTimeoutException) {
                throw new IptvApiTimeoutException();
            }
            throw new IptvApiConnectionException();
        } catch (RuntimeException ex) {
            throw new IptvApiConnectionException();
        }
    }

    private byte[] read(ClientHttpResponse response, long start) throws IOException {
        int code = response.getStatusCode().value();
        // Close the stream here so RestTemplate cleanup does not drain a rejected or oversized response.
        try (var stream = response.getBody()) {
            if (code != 200) {
                throw new IptvApiException(code, "HTTP " + code);
            }
            if (response.getHeaders().getContentLength() > MAX_BYTES) {
                throw new IptvApiException(-4, "响应超出限制");
            }
            var bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = stream.read(buffer)) != -1) {
                if (bytes.size() + count > MAX_BYTES) {
                    throw new IptvApiException(-4, "响应超出限制");
                }
                if (elapsed(start) > timeout) {
                    throw new IptvApiTimeoutException();
                }
                bytes.write(buffer, 0, count);
            }
            return bytes.toByteArray();
        } catch (IOException ex) {
            // HttpURLConnection can throw when a non-2xx result has no error stream.
            if (code != 200) {
                throw new IptvApiException(code, "HTTP " + code);
            }
            throw ex;
        }
    }

    private long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private <T> List<T> parse(byte[] data, Function<JSONObject, T> convert) {
        try {
            JSONArray array = JSON.parseArray(data);
            if (array == null || array.size() > MAX_ROWS) {
                throw new IptvApiParseException(null);
            }
            List<T> result = new ArrayList<>(array.size());
            for (Object item : array) {
                if (!(item instanceof JSONObject row)) {
                    throw new IptvApiParseException(null);
                }
                result.add(convert.apply(row));
            }
            return result;
        } catch (IptvApiException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new IptvApiParseException(null);
        }
    }

    private List<String> keys(JSONObject row, String field, int max) {
        if (!(row.get(field) instanceof JSONArray array) || array.size() > 1000) {
            throw new IptvApiParseException(field);
        }
        List<String> keys = new ArrayList<>(array.size());
        for (Object value : array) {
            keys.add(validate(value, field, max));
        }
        return keys;
    }

    private String link(JSONObject row, String field) {
        String value = text(row, field, 2048);
        if (IptvApiProperties.parseHttpUri(value) == null) {
            throw new IptvApiParseException(field);
        }
        return value;
    }

    private String text(JSONObject row, String field, int max) {
        return validate(row.get(field), field, max);
    }

    private String validate(Object value, String field, int max) {
        if (!(value instanceof String text) || text.isBlank() || !text.equals(text.strip()) || text.length() > max
            || text.indexOf('\0') >= 0) {
            throw new IptvApiParseException(field);
        }
        return text;
    }
}
