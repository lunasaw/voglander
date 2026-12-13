package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaAdmissions;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Operation;
import java.util.Set;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.zlm.api.ZlmRestService;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@TechnicalScheduler(category = TechnicalScheduler.Category.MAINTENANCE)
@Component
public class OnvifMedia {
    static final String APP = "onvif-preview";
    static final String VHOST = "__defaultVhost__";
    private static final long LEASE_MS = 300_000;
    private static final int MAX_PREVIEWS = 24;

    record NodeOption(String id, String name) {}
    record Discovery(String name, String address, String hardware) {}
    record Preview(String stream, String node, String vhost, String app, long expiresAt) {}
    private record Lease(String camera, MediaNodeDTO node, long expiresAt, String owner,
        RegionalMediaAdmissions.Claim regionalClaim) {}

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RegionalMediaAdmissions regional;
    private final MediaNodeManager nodes;
    private final OnvifNetwork network;
    private final boolean nativeUriEnabled;
    private final Clock clock = Clock.systemUTC();
    private final Semaphore discoverySlots = new Semaphore(1);
    private final Semaphore previewSlots = new Semaphore(MAX_PREVIEWS);
    private final Map<String, Lease> leases = new ConcurrentHashMap<>();

    OnvifMedia(MediaNodeManager nodes, OnvifNetwork network,
        @Value("${voglander.onvif.native-uri-enabled:false}") boolean nativeUriEnabled) {
        this.nodes = nodes;
        this.network = network;
        this.nativeUriEnabled = nativeUriEnabled;
    }

    MediaNodeDTO node(String key) {
        if (key == null || !key.matches("[A-Za-z0-9_.:-]{1,128}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择媒体节点");
        var node = nodes.getDTOByServerId(key);
        if (node == null || !Boolean.TRUE.equals(node.getEnabled())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "媒体节点不存在或未启用");
        }
        return node;
    }

    List<NodeOption> options() {
        return nodes.getEnabledNodes().stream().filter(n -> Boolean.TRUE.equals(n.getEnabled()))
            .map(n -> new NodeOption(n.getServerId(), label(n.getName(), n.getServerId()))).toList();
    }

    boolean canDiscover() { return network.canDiscover(); }

    List<Discovery> discover(String key) {
        if (!canDiscover()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "尚未配置允许网段或启用局域网发现");
        MediaNodeDTO node = node(key);
        if (!discoverySlots.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "已有发现任务在运行");
        try {
            // Multicast only; do not accept a caller-controlled subnet scan.
            JSONObject result = zlm(node, "searchOnvifDevice", Map.of("timeout_ms", 2500));
            if (!canDiscover()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "局域网发现已停用");
            var rows = result.getJSONArray("data");
            if (rows == null) return List.of();
            Map<String, Discovery> devices = new LinkedHashMap<>();
            for (Object value : rows) {
                if (!(value instanceof JSONObject row)) continue;
                try {
                    URI addr = network.device(row.getString("onvif_url"));
                    devices.putIfAbsent(addr.toString(), new Discovery(label(row.getString("name"), addr.getHost()),
                        addr.toString(), label(row.getString("hardware"), "")));
                    if (devices.size() == 100) break;
                } catch (ResponseStatusException ignored) {
                    // Ignore devices advertising addresses outside the operator's configured networks.
                }
            }
            return new ArrayList<>(devices.values());
        } finally {
            discoverySlots.release();
        }
    }

    URI defaultUri(OnvifRegistry.Camera camera, URI endpoint, OnvifSoap.Credentials auth) {
        if (!nativeUriEnabled) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "该媒体节点未启用 ZLM 默认码流查询");
        }
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("onvif_url", endpoint.toString());
        if (auth != null && auth.username() != null && !auth.username().isBlank()) {
            parameters.put("user_name", auth.username());
            parameters.put("passwd", auth.password() == null ? "" : auth.password());
        }
        String raw = zlm(node(camera.node()), "getStreamUrl", parameters).getString("url");
        // The ZLM resolver can include configured RTSP userinfo. Discard it and use in-memory credentials separately.
        if (raw == null) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "媒体节点未返回播放地址");
        URI uri;
        try { uri = URI.create(raw); }
        catch (IllegalArgumentException ex) { throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "媒体节点返回了无效地址"); }
        if (uri.getRawUserInfo() != null && uri.getRawAuthority() != null) {
            raw = raw.replace(uri.getRawAuthority(), uri.getRawAuthority().substring(uri.getRawAuthority().lastIndexOf('@') + 1));
        }
        return network.rtsp(endpoint, raw);
    }

    boolean nativeUriEnabled() { return nativeUriEnabled; }

    boolean regionalRouteEnabled(OnvifRegistry.Camera camera) {
        return regional != null && regional.governed("onvif-" + camera.id());
    }

    Preview start(OnvifRegistry.Camera camera, URI rtsp, OnvifSoap.Credentials auth, String owner) {
        return start(camera, rtsp, auth, owner, LEASE_MS, false);
    }

    Preview startCascade(OnvifRegistry.Camera camera, URI rtsp, OnvifSoap.Credentials auth, String owner) {
        return start(camera, rtsp, auth, owner, java.time.Duration.ofHours(2).toMillis(), true);
    }

    private Preview start(OnvifRegistry.Camera camera, URI rtsp, OnvifSoap.Credentials auth, String owner, long leaseMs,
        boolean cascade) {
        network.device(camera.address());
        if (!previewSlots.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "预览连接已满");
        String stream = UUID.randomUUID().toString().replace("-", "");
        long expires = clock.millis() + leaseMs;
        RegionalMediaAdmissions.Claim claim = null;
        MediaNodeDTO node = null;
        boolean proxyStarted = false;
        try {
            String deviceId = "onvif-" + camera.id();
            if (regional != null && regional.governed(deviceId)) {
                try {
                    claim = regional.reserve("onvif:" + stream, deviceId,
                        cascade ? Set.of(Operation.ONVIF_PULL, Operation.GB_SEND) : Set.of(Operation.ONVIF_PULL));
                } catch (IllegalStateException ex) {
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
                }
            }
            node = claim == null ? node(camera.node()) : claim.node();
            zlm(node, "addStreamProxy", Map.of("vhost", VHOST, "app", APP, "stream", stream,
                "url", playbackUrl(rtsp, auth), "retry_count", 1, "timeout_sec", 5,
                "auto_close", 1, "enable_mp4", 0, "enable_hls", 0), claim != null);
            proxyStarted = true;
            if (claim != null) regional.activate(claim);
            leases.put(stream, new Lease(camera.id(), node, expires, owner, claim));
            return new Preview(stream, node.getServerId(), VHOST, APP, expires);
        } catch (RuntimeException ex) {
            try {
                if (proxyStarted || (claim != null && node != null)) {
                    zlm(node, "delStreamProxy", Map.of("key", VHOST + "/" + APP + "/" + stream));
                }
            } catch (RuntimeException ignored) { /* Proxy also requests auto_close. */ }
            finally {
                previewSlots.release();
                if (claim != null) regional.release(claim);
            }
            throw ex;
        }
    }

    void stop(String camera, String stream, String owner) {
        Lease lease = leases.get(stream);
        if (lease == null) return;
        if (!lease.camera().equals(camera) || !lease.owner().equals(owner)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "预览不存在");
        close(stream, lease);
    }

    @Scheduled(fixedDelay = 30000)
    public void expire() {
        long now = clock.millis();
        leases.forEach((stream, lease) -> {
            if (lease.expiresAt() <= now) {
                try { close(stream, lease); }
                catch (ResponseStatusException ignored) {
                    // Once the lease has expired, the node's auto_close remains the fallback.
                    if (leases.remove(stream, lease)) {
                        previewSlots.release();
                        if (lease.regionalClaim() != null) regional.release(lease.regionalClaim());
                    }
                }
            }
        });
    }

    private void close(String stream, Lease lease) {
        zlm(lease.node(), "delStreamProxy", Map.of("key", VHOST + "/" + APP + "/" + stream));
        if (leases.remove(stream, lease)) {
            previewSlots.release();
            if (lease.regionalClaim() != null) regional.release(lease.regionalClaim());
        }
    }

    boolean labArchiveOnline(String nodeId, String app, String stream) {
        return sourceOnline(nodeId, app, stream);
    }

    MediaNodeDTO pinnedPreviewNode(String stream) {
        Lease lease = leases.get(stream);
        if (lease == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "预览不存在");
        return lease.node();
    }

    boolean sourceOnline(String nodeId, String app, String stream) {
        return sourceOnline(node(nodeId), app, stream);
    }

    boolean sourceOnline(MediaNodeDTO node, String app, String stream) {
        return Boolean.TRUE.equals(zlm(node, "isMediaOnline",
            Map.of("schema", "rtsp", "vhost", VHOST, "app", app, "stream", stream)).getBoolean("online"));
    }

    void closeLabArchive(String nodeId, String app, String stream) {
        closeArchiveOnNode(node(nodeId), app, stream);
    }

    void closeArchiveOnNode(MediaNodeDTO node, String app, String stream) {
        zlm(node, "close_streams", Map.of("vhost", VHOST, "app", app, "stream", stream, "force", 1));
    }

    private static JSONObject zlm(MediaNodeDTO node, String operation, Map<String, ?> params) {
        return zlm(node, operation, params, false);
    }

    /** One bounded transport retry for a regional add using the same unique app/stream key. */
    private static JSONObject zlm(MediaNodeDTO node, String operation, Map<String, ?> params, boolean retryTransport) {
        for (int attempt = 0; attempt < (retryTransport ? 2 : 1); attempt++) {
            try {
                var response = JSON.parseObject(ZlmRestService.doApiJson(node.getHost(), node.getSecret(), "/index/api/" + operation,
                    JSON.toJSONString(params)));
                if (response != null) {
                    if (Integer.valueOf(0).equals(response.getInteger("code"))) return response;
                    // The server definitely responded; never retry a semantic refusal.
                    break;
                }
            } catch (RuntimeException ignored) {
                // An old pooled connection can fail on the first request after a ZLM restart.
                // Do not expose transport causes: they may contain the ZLM secret or camera credentials.
            }
        }
        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "媒体节点不支持该操作或未能完成请求");
    }

    static String playbackUrl(URI target, OnvifSoap.Credentials auth) {
        if (auth == null || auth.username() == null || auth.username().isBlank()) return target.toASCIIString();
        return "rtsp://" + encode(auth.username()) + ":" + encode(auth.password() == null ? "" : auth.password()) + "@"
            + target.toASCIIString().substring("rtsp://".length());
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String label(String value, String fallback) {
        if (value == null || value.isBlank()) return fallback;
        return value.substring(0, Math.min(value.length(), 80));
    }
}
