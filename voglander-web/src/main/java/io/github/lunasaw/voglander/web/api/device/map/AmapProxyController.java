package io.github.lunasaw.voglander.web.api.device.map;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Provider-specific same-origin service host for AMap JS API. Never a general-purpose HTTP relay. */
@RestController
@ConditionalOnProperty(name = "voglander.device-map.enabled", havingValue = "true")
public class AmapProxyController {
    private static final Logger LOG = LoggerFactory.getLogger(AmapProxyController.class);
    private static final String PREFIX = "/_AMapService/";
    private static final int MAX_BODY = 2_097_152;
    private static final Map<String, String> PROVIDER_HOST = Map.of(
        "v3/log/init", "restapi.amap.com",
        "v3/direction/walking", "restapi.amap.com",
        "v3/assistant/coordinate/convert", "restapi.amap.com",
        "v4/map/styles", "webapi.amap.com");
    private final HttpClient client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(4)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final String key;
    private final String securityCode;

    public AmapProxyController(@Value("${voglander.device-map.amap-web-key:}") String key,
        @Value("${voglander.device-map.amap-security-code:}") String securityCode) {
        this.key = key.strip();
        this.securityCode = securityCode.strip();
    }

    /** Browser bootstrap configuration; the service security code never leaves this controller. */
    public Optional<String> browserKey() {
        return key.matches("[A-Za-z0-9_]{8,128}") && securityCode.matches("[a-fA-F0-9]{32}")
            ? Optional.of(key) : Optional.empty();
    }

    @GetMapping({PREFIX + "v3/log/init", PREFIX + "v3/direction/walking",
        PREFIX + "v3/assistant/coordinate/convert", PREFIX + "v4/map/styles"})
    public ResponseEntity<byte[]> get(HttpServletRequest request) {
        if (browserKey().isEmpty()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        try {
            String path = request.getRequestURI().substring(request.getContextPath().length() + PREFIX.length());
            URI target = upstream(path, request.getQueryString(), key, securityCode);
            var outbound = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(10))
                .header("Accept", "application/javascript, application/json, */*").GET();
            copyBrowserOrigin(request, outbound);
            var upstream = client.send(outbound.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (var input = upstream.body()) {
                String type = upstream.headers().firstValue(HttpHeaders.CONTENT_TYPE).orElse("");
                String kind = type.toLowerCase(Locale.ROOT).split(";", 2)[0].strip();
                byte[] bytes = input.readNBytes(MAX_BODY + 1);
                if (upstream.statusCode() != 200 || bytes.length > MAX_BODY
                    || !allowedMedia(path, kind)) {
                    LOG.warn("AMap provider rejected response: endpoint={}, HTTP={}, media={}", path, upstream.statusCode(), kind);
                    return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
                }
                // JavaScript SDK supports JSONP. Relaying only the provider's JSON/JS prevents rendering HTML errors.
                return ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, type)
                    .cacheControl(CacheControl.noStore()).body(bytes);
            }
        } catch (IllegalArgumentException malformed) {
            return ResponseEntity.badRequest().build();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        } catch (IOException failure) {
            LOG.warn("AMap provider network failure: {}", failure.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
        }
    }

    static boolean allowedMedia(String path, String kind) {
        return java.util.Set.of("application/javascript", "text/javascript", "application/json",
            "application/x-javascript", "text/plain").contains(kind)
            || ("v3/log/init".equals(path) && "application/octet-stream".equals(kind));
    }

    private static void copyBrowserOrigin(HttpServletRequest request, HttpRequest.Builder outbound) {
        String referrer = request.getHeader(HttpHeaders.REFERER);
        if (referrer == null) return;
        try {
            URI uri = URI.create(referrer);
            if (uri.getHost() == null || uri.getUserInfo() != null
                || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) return;
            String host = request.getHeader(HttpHeaders.HOST);
            if (host == null || !host.equalsIgnoreCase(uri.getAuthority())) return;
            String origin = uri.getScheme() + "://" + uri.getAuthority();
            outbound.header(HttpHeaders.REFERER, origin + '/').header(HttpHeaders.ORIGIN, origin);
        } catch (IllegalArgumentException invalid) {
            // Referrer is optional; never forward arbitrary headers or a user-supplied URL.
        }
    }

    static URI upstream(String path, String rawQuery, String key, String securityCode) {
        String host = PROVIDER_HOST.get(path);
        if (host == null || rawQuery != null && rawQuery.length() > 8192) throw invalid();
        var args = new ArrayList<String>();
        boolean receivedKey = false;
        boolean callback = false;
        if (rawQuery != null) {
            for (String entry : rawQuery.split("&")) {
                if (entry.isEmpty()) continue;
                int separator = entry.indexOf('=');
                String name = decode(separator >= 0 ? entry.substring(0, separator) : entry);
                String value = separator >= 0 ? decode(entry.substring(separator + 1)) : "";
                if (!name.matches("[A-Za-z0-9_.-]{1,64}") || "jscode".equalsIgnoreCase(name)) throw invalid();
                if ("key".equalsIgnoreCase(name)) {
                    if (receivedKey || !key.equals(value)) throw invalid();
                    receivedKey = true;
                    name = "key";
                }
                if ("callback".equalsIgnoreCase(name) || "jsonp".equalsIgnoreCase(name)) {
                    if (callback || !value.matches("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*")) throw invalid();
                    callback = true;
                }
                args.add(encode(name) + "=" + encode(value));
            }
        }
        if (!receivedKey) args.add("key=" + encode(key));
        args.add("jscode=" + encode(securityCode));
        return URI.create("https://" + host + "/" + path + "?" + String.join("&", args));
    }

    private static String decode(String value) { return URLDecoder.decode(value, StandardCharsets.UTF_8); }
    private static String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid AMap provider request"); }
}
