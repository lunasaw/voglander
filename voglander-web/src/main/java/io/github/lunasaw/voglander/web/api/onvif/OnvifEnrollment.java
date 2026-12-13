package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** One enrollment path for manual adds and opt-in scheduled discovery. */
@TechnicalScheduler(category = TechnicalScheduler.Category.PROTOCOL)
@Component
class OnvifEnrollment {
    private final OnvifNetwork network;
    private final OnvifMedia media;
    private final OnvifSoap soap;
    private final OnvifRegistry registry;
    private final List<String> discoveryNodes;
    private final AtomicBoolean scanning = new AtomicBoolean();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "onvif-discovery");
        thread.setDaemon(true);
        return thread;
    });

    OnvifEnrollment(OnvifNetwork network, OnvifMedia media, OnvifSoap soap, OnvifRegistry registry,
        @Value("${voglander.onvif.auto-enroll-nodes:}") String discoveryNodes) {
        this.network = network;
        this.media = media;
        this.soap = soap;
        this.registry = registry;
        this.discoveryNodes = Arrays.stream(discoveryNodes.split(",")).map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
    }

    OnvifRegistry.Camera save(String id, String name, String node, String address) {
        if (id != null && registry.get(id).offlineExample()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "启动示例设备不可编辑，请添加实际设备");
        }
        URI endpoint = network.device(address);
        if (endpoint.getRawQuery() != null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "设备服务地址不能包含查询参数");
        media.node(node);
        return registry.save(id, name, node, endpoint.toString());
    }

    @Scheduled(fixedDelayString = "${voglander.onvif.discovery-interval-ms:300000}", initialDelayString = "${voglander.onvif.discovery-interval-ms:300000}")
    public void discoverAndEnroll() {
        if (discoveryNodes.isEmpty() || !media.canDiscover() || !scanning.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try { scan(); }
            finally { scanning.set(false); }
        });
    }

    private void scan() {
        for (String node : discoveryNodes) {
            List<OnvifMedia.Discovery> hits;
            try { hits = media.discover(node); } catch (ResponseStatusException ex) { continue; }
            for (var hit : hits.stream().limit(16).toList()) {
                if (Thread.currentThread().isInterrupted()) return;
                if (registry.find(node, hit.address()) != null) continue;
                try {
                    // Protected cameras remain manually enrollable and are not guessed or attempted with credentials.
                    soap.inspect(network.device(hit.address()), null);
                    save(null, hit.name(), node, hit.address());
                } catch (ResponseStatusException ignored) {
                    // A missed or unauthenticated response does not mark the camera offline.
                }
            }
        }
    }
    @PreDestroy
    void close() {
        worker.shutdownNow();
    }
}
