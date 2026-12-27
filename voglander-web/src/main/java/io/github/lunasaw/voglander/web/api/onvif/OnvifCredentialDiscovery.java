package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.voglander.manager.manager.OnvifCredentialPolicy;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Administrator-operated credential rules, separate from unauthenticated discovery and automatic enrollment. */
@RestController
@RequestMapping("/api/v1/onvif/credential-discovery")
class OnvifCredentialDiscovery {
    record Rules(boolean available, List<OnvifCredentialBook.RuleView> items) {}
    record Candidate(String name, String address, String hardware, String state,
                     String rule, OnvifSoap.Information info) {}
    record Approval(String node, String address, String name, String manufacturer, String ruleId) {}
    record Confirmed(OnvifRegistry.Camera camera, OnvifSoap.Information info) {}

    private final OnvifCredentialBook book;
    private final OnvifMedia media;
    private final OnvifNetwork network;
    private final OnvifRegistry registry;
    private final OnvifEnrollment enrollment;
    private final OnvifSoap soap;
    private final Semaphore active = new Semaphore(1);
    private final Map<String, Long> recent = new LinkedHashMap<>();
    private final Map<String, String> lastProbe = new LinkedHashMap<>();
    private static final long REVIEW_WINDOW_MS = Duration.ofMinutes(10).toMillis();

    private synchronized void remember(String node, String endpoint) {
        long now = System.currentTimeMillis();
        recent.entrySet().removeIf(entry -> entry.getValue() <= now);
        recent.put(node + "\n" + endpoint, now + REVIEW_WINDOW_MS);
        while (recent.size() > 512) recent.remove(recent.keySet().iterator().next());
    }

    private synchronized boolean recentlyDiscovered(String node, String endpoint) {
        return recent.getOrDefault(node + "\n" + endpoint, 0L) > System.currentTimeMillis();
    }

    OnvifCredentialDiscovery(OnvifCredentialBook book, OnvifMedia media, OnvifNetwork network,
                             OnvifRegistry registry, OnvifEnrollment enrollment, OnvifSoap soap) {
        this.book = book;
        this.media = media;
        this.network = network;
        this.registry = registry;
        this.enrollment = enrollment;
        this.soap = soap;
    }

    @GetMapping("/rules")
    public AjaxResult<Rules> rules(@RequestAttribute("onvifActor") String actor) {
        admin(actor);
        return AjaxResult.success(new Rules(book.available(), book.rules()));
    }

    @PostMapping("/rules")
    public AjaxResult<OnvifCredentialBook.RuleView> create(@RequestAttribute("onvifActor") String actor,
        @RequestBody OnvifCredentialBook.RuleInput input) {
        return upsert(actor, null, input);
    }

    @PutMapping("/rules/{id}")
    public AjaxResult<OnvifCredentialBook.RuleView> edit(@RequestAttribute("onvifActor") String actor,
        @PathVariable String id, @RequestBody OnvifCredentialBook.RuleInput input) {
        return upsert(actor, id, input);
    }

    private AjaxResult<OnvifCredentialBook.RuleView> upsert(String actor, String id, OnvifCredentialBook.RuleInput input) {
        admin(actor);
        media.node(input.node());
        return AjaxResult.success(book.save(id, input));
    }

    @DeleteMapping("/rules/{id}")
    public AjaxResult<Void> remove(@RequestAttribute("onvifActor") String actor, @PathVariable String id) {
        admin(actor);
        book.delete(id);
        return AjaxResult.success();
    }

    @PostMapping("/scan")
    public AjaxResult<List<Candidate>> scan(@RequestAttribute("onvifActor") String actor, @RequestParam String node) {
        admin(actor);
        if (!active.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "已有发现验证在运行");
        try {
            List<Candidate> rows = new ArrayList<>();
            int remaining = 2; // Bound synchronous probes; remaining devices stay visible without a password attempt.
            List<OnvifMedia.Discovery> hits = media.discover(node).stream()
                .sorted(java.util.Comparator.comparing(OnvifMedia.Discovery::address)).limit(64).toList();
            int start = 0;
            String cursor = lastProbe.get(node);
            if (cursor != null && !hits.isEmpty()) {
                while (start < hits.size() && hits.get(start).address().compareTo(cursor) <= 0) start++;
            }
            for (int i = 0; i < hits.size(); i++) {
                var hit = hits.get((start + i) % hits.size());
                var endpoint = network.device(hit.address());
                remember(node, endpoint.toString());
                var camera = registry.find(node, endpoint.toString());
                var trusted = camera == null ? null : book.trust(camera);
                var rule = trusted == null ? null : book.match(trusted, endpoint).orElse(null);
                if (trusted == null || rule == null || remaining == 0) {
                    rows.add(new Candidate(hit.name(), hit.address(), hit.hardware(),
                        trusted == null ? "pending" : rule == null ? "no-rule" : "deferred", null, null));
                    continue;
                }
                remaining--;
                lastProbe.put(node, hit.address());
                while (lastProbe.size() > 128) lastProbe.remove(lastProbe.keySet().iterator().next());
                try {
                    var info = soap.inspect(endpoint, book.credentials(rule.id(), node, endpoint, trusted.manufacturer()));
                    if (!trusted.manufacturer().equals(OnvifCredentialPolicy.vendor(info.manufacturer()))
                        || !trusted.serial().equals(info.serial() == null ? "" : info.serial().strip())) {
                        rows.add(new Candidate(hit.name(), hit.address(), hit.hardware(), "identity-changed", rule.label(), null));
                    } else {
                        rows.add(new Candidate(hit.name(), hit.address(), hit.hardware(), "verified", rule.label(), info));
                    }
                } catch (ResponseStatusException ex) {
                    rows.add(new Candidate(hit.name(), hit.address(), hit.hardware(), "verify-failed", rule.label(), null));
                }
            }
            return AjaxResult.success(rows);
        } finally {
            active.release();
        }
    }

    @PostMapping("/confirm")
    @Transactional
    public AjaxResult<Confirmed> confirm(@RequestAttribute("onvifActor") String actor, @RequestBody Approval input) {
        admin(actor);
        if (input.name() == null || input.name().isBlank() || input.name().length() > 80)
            throw OnvifCredentialBook.bad("设备名称需在 1 到 80 字符之间");
        var endpoint = network.device(input.address());
        if (endpoint.getRawQuery() != null) throw OnvifCredentialBook.bad("服务地址不能包含查询参数");
        media.node(input.node());
        if (!recentlyDiscovered(input.node(), endpoint.toString()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该候选设备的发现结果已过期，请重新扫描");
        String confirmedVendor = OnvifCredentialPolicy.vendor(input.manufacturer());
        if (!active.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "已有发现验证在运行");
        try {
            var info = soap.inspect(endpoint, book.credentials(input.ruleId(), input.node(), endpoint, confirmedVendor));
            if (!confirmedVendor.isEmpty() && !confirmedVendor.equals(OnvifCredentialPolicy.vendor(info.manufacturer())))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "实际厂商与确认的厂商不一致，没有采纳该设备");
            if (info.serial() == null || info.serial().isBlank())
                throw new ResponseStatusException(HttpStatus.CONFLICT, "未返回序列号，不能授权自动复用凭据");
            var camera = registry.find(input.node(), endpoint.toString());
            if (camera == null) camera = enrollment.save(null, input.name(), input.node(), endpoint.toString());
            book.trust(camera, info);
            return AjaxResult.success(new Confirmed(camera, info));
        } finally {
            active.release();
        }
    }

    private static void admin(String actor) {
        if (!"1".equals(actor)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅站点管理员可以管理发现凭据");
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> rejected(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(AjaxResult.error(error.getStatusCode().value(), error.getReason()));
    }

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<AjaxResult<Void>> unavailable() {
        return ResponseEntity.internalServerError().body(AjaxResult.error(500, "ONVIF 凭据操作无法完成"));
    }
}
