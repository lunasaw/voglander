package io.github.lunasaw.voglander.service.tianyan;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog.AdministrativeRegion;

/** Optional provider may suggest codes only; the offline catalog stays authoritative. */
@Service
public final class AdministrativeRegionLookup {
    private static final int LIMIT = 50, MAX_BYTES = 64 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
        .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(12).maxStringLength(4096).build()).build());
    private final TianyanRegionCatalog catalog;
    private final Provider online;
    private final AmapWebServiceCredentialResolver credentials;
    private final LongSupplier nanos;
    private final AtomicLong lastRequest = new AtomicLong(Long.MIN_VALUE);

    @Autowired
    public AdministrativeRegionLookup(TianyanRegionCatalog catalog, AmapWebServiceCredentialResolver credentials,
        @Value("${voglander.regions.amap-lookup-enabled:true}") boolean enabled) {
        this(catalog, credentials, enabled ? amap() : null, System::nanoTime);
    }

    public AdministrativeRegionLookup(TianyanRegionCatalog catalog, String key, String keyFile, boolean enabled) {
        this(catalog, new AmapWebServiceCredentialResolver(key, keyFile, (TianyanReferenceRoutes.RuntimeCredential) null), enabled);
    }

    AdministrativeRegionLookup(TianyanRegionCatalog catalog, AmapWebServiceCredentialResolver credentials,
        Provider online, LongSupplier nanos) {
        this.catalog = catalog;
        this.credentials = credentials;
        this.online = online;
        this.nanos = nanos;
    }

    record VerifiedCode(String code, String parent, String level) {}
    @FunctionalInterface interface Provider { Set<VerifiedCode> lookup(String code, String credential) throws Exception; }
    public record Result(String regionVersion, String catalogReviewStatus, String catalogIdentity, String source, String providerStatus, List<AdministrativeRegion> items) {}

    public Result lookup(String query, String version, String requestedSource) {
        if (version != null && !catalog.version().equals(version)) {
            throw new ServiceException(409, "区划版本不一致，请重新加载行政区划");
        }
        String q = query == null ? "" : query.strip();
        if (q.isEmpty() || q.length() > 32 || q.codePoints().anyMatch(Character::isISOControl)
            || !(requestedSource == null || "offline".equals(requestedSource) || "amap".equals(requestedSource))) {
            throw new ServiceException(ServiceExceptionEnum.PARAM_ERROR.getCode(), "请输入有效区划名称或编码");
        }
        if (!"amap".equals(requestedSource)) return fallback(q, "NOT_REQUESTED");
        // Only explicit canonical six-digit identifiers may be sent outside the application.
        var selected = q.matches("[0-9]{6}") ? catalog.administrativeRegion(q) : null;
        if (selected == null) return fallback(q, "NO_MATCH");
        var children = catalog.administrativeChildren(q);
        var offline = new ArrayList<AdministrativeRegion>();
        offline.add(selected);
        offline.addAll(children.stream().limit(LIMIT - 1).toList());
        if (online == null) return new Result(catalog.version(), catalog.reviewStatus(), catalog.bindingIdentity(), "offline", "DISABLED", List.copyOf(offline));
        final String key;
        try {
            key = credentials.effectiveKey();
        } catch (RuntimeException unavailable) {
            return new Result(catalog.version(), catalog.reviewStatus(), catalog.bindingIdentity(), "offline", "UNAVAILABLE", List.copyOf(offline));
        }
        if (key.isEmpty()) return new Result(catalog.version(), catalog.reviewStatus(), catalog.bindingIdentity(), "offline", "DISABLED", List.copyOf(offline));
        long now = nanos.getAsLong(), last = lastRequest.get();
        if ((last != Long.MIN_VALUE && now - last < TimeUnit.SECONDS.toNanos(2)) || !lastRequest.compareAndSet(last, now)) {
            return new Result(catalog.version(), catalog.reviewStatus(), catalog.bindingIdentity(), "offline", "UNAVAILABLE", List.copyOf(offline));
        }
        try {
            var codes = online.lookup(q, key);
            var verified = new ArrayList<AdministrativeRegion>();
            boolean parentVerified = codes.contains(new VerifiedCode(q, null, selected.level()));
            if (parentVerified) {
                verified.add(selected);
                children.stream().filter(row -> codes.contains(new VerifiedCode(row.code(), q, row.level())))
                    .limit(LIMIT - 1).forEach(verified::add);
            }
            if (!parentVerified || (selected.hasChildren() && verified.size() == 1)) {
                return new Result(catalog.version(), catalog.reviewStatus(), catalog.bindingIdentity(), "offline", "NO_MATCH", List.copyOf(offline));
            }
            return new Result(catalog.version(), catalog.reviewStatus(), catalog.bindingIdentity(), "amap", "MATCHED", List.copyOf(verified));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Result(catalog.version(), catalog.reviewStatus(), catalog.bindingIdentity(), "offline", "UNAVAILABLE", List.copyOf(offline));
        } catch (Exception unavailable) {
            return new Result(catalog.version(), catalog.reviewStatus(), catalog.bindingIdentity(), "offline", "UNAVAILABLE", List.copyOf(offline));
        }
    }

    private Result fallback(String q, String status) {
        return new Result(catalog.version(), catalog.reviewStatus(), catalog.bindingIdentity(), "offline", status, catalog.administrativeSearch(q, null, LIMIT));
    }

    private static Provider amap() {
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER).build();
        return (q, secret) -> {
            URI uri = URI.create("https://restapi.amap.com/v3/config/district?subdistrict=1&extensions=base"
                + "&keywords=" + URLEncoder.encode(q, StandardCharsets.UTF_8) + "&key=" + secret);
            var call = client.sendAsync(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(3)).GET().build(),
                response -> new LimitedBody());
            try {
                var response = call.get(3, TimeUnit.SECONDS);
                if (response.statusCode() != 200) throw new IllegalStateException("区划供应商暂不可用");
                return canonicalCodes(response.body());
            } finally {
                if (!call.isDone()) call.cancel(true);
            }
        };
    }

    static Set<VerifiedCode> canonicalCodes(byte[] body) throws Exception {
        var root = JSON.readTree(body);
        if (root == null || !"1".equals(root.path("status").asText()) || !root.path("districts").isArray()) {
            throw new IllegalStateException("区划供应商暂不可用");
        }
        var codes = new HashSet<VerifiedCode>();
        for (var row : root.path("districts")) {
            VerifiedCode parent = providerRow(row, null);
            if (parent == null) continue;
            codes.add(parent);
            for (var child : row.path("districts")) {
                VerifiedCode item = providerRow(child, parent.code());
                if (item != null) codes.add(item);
            }
        }
        return Set.copyOf(codes);
    }

    private static VerifiedCode providerRow(com.fasterxml.jackson.databind.JsonNode row, String parent) {
        String code = row.path("adcode").asText("");
        String level = row.path("level").asText("");
        // Street rows can reuse their district's code; wrong-level or same-code children are not verified.
        return Set.of("province", "city", "district").contains(level) && code.matches("[0-9]{6}") && !code.equals(parent)
            ? new VerifiedCode(code, parent, level.toUpperCase(Locale.ROOT)) : null;
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        @Override public CompletionStage<byte[]> getBody() { return result; }
        @Override public void onSubscribe(Flow.Subscription value) { subscription = value; value.request(1); }
        @Override public void onNext(List<ByteBuffer> chunks) {
            for (var chunk : chunks) {
                if (chunk.remaining() > MAX_BYTES - out.size()) {
                    subscription.cancel();
                    onError(new IllegalStateException("区划响应超限"));
                    return;
                }
                byte[] bytes = new byte[chunk.remaining()];
                chunk.get(bytes);
                out.writeBytes(bytes);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable error) { result.completeExceptionally(error); }
        @Override public void onComplete() { result.complete(out.toByteArray()); }
    }
}
