package io.github.lunasaw.voglander.manager.cluster;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Health;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Expiring authenticated observations of opted-in ZLM nodes. Never interferes with live sessions. */
@Component
@TechnicalScheduler(category = TechnicalScheduler.Category.MAINTENANCE)
public class RegionalMediaHealth {
    private static final long MAX_AGE_NANOS = Duration.ofSeconds(12).toNanos();
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private final RegionalMediaStore store;
    private final MediaNodeManager nodes;
    private final ObjectMapper json;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT)
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private final Map<String, Observation> seen = new ConcurrentHashMap<>();
    private final Map<String, Endpoint> inflight = new ConcurrentHashMap<>();
    private final Semaphore budget = new Semaphore(64);

    public RegionalMediaHealth(RegionalMediaStore store, MediaNodeManager nodes, ObjectMapper json) {
        this.store = store;
        this.nodes = nodes;
        this.json = json;
    }

    private record Endpoint(String host, String secret) {
        @Override public String toString() { return "registered ZLM endpoint"; }
    }

    private record Observation(Endpoint endpoint, Health health, long checked) {}

    public Health health(MediaNodeDTO node) {
        var observation = seen.get(node.getServerId());
        if (observation == null || !observation.endpoint().equals(endpoint(node))
            || System.nanoTime() - observation.checked() > MAX_AGE_NANOS) return Health.UNKNOWN;
        return observation.health();
    }

    @Scheduled(fixedDelay = 4_000)
    void refresh() {
        var configured = store.read().filter(RegionalMediaTopology::dispatchEnabled)
            .map(RegionalMediaTopology::nodes).orElseGet(Map::of);
        seen.keySet().removeIf(key -> !configured.containsKey(key));
        configured.keySet().stream().filter(id -> !inflight.containsKey(id)).sorted(Comparator.comparingLong(id -> {
            var previous = seen.get(id);
            return previous == null ? Long.MIN_VALUE : previous.checked();
        })).forEach(id -> {
            var node = nodes.getDTOByServerId(id);
            if (node != null && Boolean.TRUE.equals(node.getEnabled())) start(node);
        });
    }

    /**
     * Use both the pull registry (including reconnecting proxies) and the
     * published-media registry. Anything other than an authenticated, well-formed observation is unknown.
     */
    Optional<Set<String>> previewStreams(MediaNodeDTO node) {
        if (health(node) != Health.READY) return Optional.empty();
        Set<String> present = new HashSet<>();
        try {
            for (JsonNode row : registry(node, "listStreamProxy", "")) {
                if (!row.path("key").isTextual()) return Optional.empty();
                String key = row.path("key").textValue();
                String prefix = "__defaultVhost__/onvif-preview/";
                if (key.startsWith(prefix)) present.add(key.substring(prefix.length()));
            }
            for (JsonNode row : registry(node, "getMediaList", "&vhost=__defaultVhost__&app=onvif-preview")) {
                if (!row.path("stream").isTextual()) return Optional.empty();
                present.add(row.path("stream").textValue());
            }
            return health(node) == Health.READY ? Optional.of(Set.copyOf(present)) : Optional.empty();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception ex) {
            // Transport and parse failures are not negative evidence. Do not log raw registry payloads.
            return Optional.empty();
        }
    }

    private JsonNode registry(MediaNodeDTO node, String operation, String filter) throws Exception {
        // The endpoint was matched to the configured node identity by the health check.
        URI base = URI.create(node.getHost());
        var request = HttpRequest.newBuilder(base.resolve("/index/api/" + operation))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .timeout(TIMEOUT)
            .POST(HttpRequest.BodyPublishers.ofString("secret="
                + URLEncoder.encode(node.getSecret(), StandardCharsets.UTF_8) + filter)).build();
        var future = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        var reply = future.orTimeout(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).get();
        if (reply.statusCode() != 200 || reply.body() == null || reply.body().length() > 512 * 1024) {
            throw new IllegalStateException("Unknown media registry");
        }
        JsonNode result = json.readTree(reply.body());
        if (result == null || !result.isObject() || !result.path("code").isIntegralNumber()
            || result.path("code").asInt(-1) != 0) throw new IllegalStateException("Unknown media registry");
        JsonNode data = result.path("data");
        // ZLM's real empty registry reply is {"code":0}, without a data field.
        if (data.isMissingNode()) return json.createArrayNode();
        if (!data.isArray()) throw new IllegalStateException("Unknown media registry");
        return data;
    }

    private void start(MediaNodeDTO node) {
        if (!budget.tryAcquire()) return;
        String id = node.getServerId();
        var key = endpoint(node);
        if (inflight.putIfAbsent(id, key) != null) {
            budget.release();
            return;
        }
        try {
            URI base = URI.create(key.host());
            if (!("http".equals(base.getScheme()) || "https".equals(base.getScheme()))
                || base.getHost() == null || base.getUserInfo() != null || base.getQuery() != null
                || base.getFragment() != null || key.secret() == null || key.secret().isBlank()) {
                complete(id, key, Health.UNAVAILABLE);
                return;
            }
            var request = HttpRequest.newBuilder(base.resolve("/index/api/getServerConfig"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .timeout(TIMEOUT)
                .POST(HttpRequest.BodyPublishers.ofString("secret=" + URLEncoder.encode(key.secret(), StandardCharsets.UTF_8)))
                .build();
            client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .orTimeout(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                .whenComplete((reply, error) ->
                    complete(id, key, error == null && matches(reply, id) ? Health.READY : Health.UNAVAILABLE));
        } catch (RuntimeException ex) {
            complete(id, key, Health.UNAVAILABLE);
        }
    }

    private boolean matches(HttpResponse<String> reply, String id) {
        if (reply.statusCode() != 200 || reply.body() == null || reply.body().length() > 512 * 1024) return false;
        try {
            var result = json.readTree(reply.body());
            var data = result.path("data");
            return result.path("code").asInt(-1) == 0 && data.isArray() && !data.isEmpty()
                && id.equals(data.path(0).path("general.mediaServerId").asText());
        } catch (Exception ex) {
            return false;
        }
    }

    private void complete(String id, Endpoint key, Health health) {
        seen.put(id, new Observation(key, health, System.nanoTime()));
        inflight.remove(id, key);
        budget.release();
    }

    private static Endpoint endpoint(MediaNodeDTO node) {
        return new Endpoint(node.getHost(), node.getSecret());
    }
}
