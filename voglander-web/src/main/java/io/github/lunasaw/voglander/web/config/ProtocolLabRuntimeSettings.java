package io.github.lunasaw.voglander.web.config;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabKeepaliveScheduler;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabMediaPushService;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.lab.LabSipClient;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.web.api.vision.VisionController;
import io.github.lunasaw.voglander.web.api.lab.controller.ManagedGbPlatformController;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import io.github.lunasaw.voglander.web.api.business.runtime.RuntimeSettingsController.Item;
import io.github.lunasaw.voglander.web.api.business.runtime.RuntimeSettingsStore;
import io.github.lunasaw.voglander.web.api.business.runtime.RuntimeSettingsStore.Definition;
import org.springframework.dao.DataAccessException;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.AsyncHandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@RestController
@RequestMapping("/business-settings/protocol-lab")
public class ProtocolLabRuntimeSettings implements WebMvcConfigurer {
    private final AuthService auth;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private ManagedGbPlatformController managed;
    private final ObjectProvider<LabMediaPushService> media;
    private final ObjectProvider<LabKeepaliveScheduler> keepalive;
    private final ObjectProvider<LabSipClient> sip;
    private final Path flag;
    private final RuntimeSettingsStore runtime;
    private final boolean available;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock(true);
    private static final String READ_LOCK = ProtocolLabRuntimeSettings.class.getName() + ".readLock";

    public ProtocolLabRuntimeSettings(AuthService auth, ObjectProvider<LabMediaPushService> media,
        ObjectProvider<LabKeepaliveScheduler> keepalive, ObjectProvider<LabSipClient> sip,
        @Value("${voglander.protocol-lab.enabled:false}") boolean available, @Value("${user.home}") String home, RuntimeSettingsStore runtime) {
        this.auth = auth;
        this.media = media;
        this.keepalive = keepalive;
        this.sip = sip;
        this.available = available;
        this.runtime = runtime;
        this.flag = Path.of(home, ".voglander", "protocol-lab-enabled");
    }

    public record Status(boolean available, boolean enabled) {}
    public record Setting(Boolean enabled) {}

    private static final Definition DEFINITION = Definition.PROTOCOL_LAB_ENABLED;

    public boolean available() { return available; }
    public boolean active() { return available && current().value(); }

    private Item current() {
        try {
            var saved = runtime.read(DEFINITION);
            if (saved.isPresent()) {
                var value = saved.get();
                return new Item(DEFINITION.id(), "BOOLEAN", available && value.enabled(), value.version(), "DATABASE", value.updatedAt());
            }
            // Preserve old persisted operator choices until the next explicit write; no backfill and no file mutation.
            if (Files.notExists(flag)) return new Item(DEFINITION.id(), "BOOLEAN", available, 0, "DEFAULT", null);
            String legacy = Files.readString(flag).strip();
            return new Item(DEFINITION.id(), "BOOLEAN", available && "true".equals(legacy), 0, "LEGACY", null);
        } catch (IOException | DataAccessException | IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "协议验证台设置暂不可读");
        }
    }

    public Item readRuntime(String token) {
        requireAdmin(token);
        return current();
    }

    public Item updateRuntime(String token, boolean enabled, long expectedVersion) {
        requireAdmin(token);
        return save(enabled, expectedVersion);
    }

    // Used by the reverse proxy to revalidate lab requests against the production user store.
    @GetMapping("/access")
    public ResponseEntity<Void> access(@RequestHeader(value="Authorization", required=false) String token) {
        requireAdmin(token);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping
    public ResponseEntity<AjaxResult<Status>> read(@RequestHeader(value="Authorization", required=false) String token) {
        requireAdmin(token);
        return result();
    }

    @PutMapping
    public ResponseEntity<AjaxResult<Status>> update(@RequestHeader(value="Authorization", required=false) String token,
        @RequestBody Setting setting) {
        requireAdmin(token);
        if (setting.enabled() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "必须指定启用状态");
        var item = save(setting.enabled(), null);
        return result(new Status(available, item.value()));
    }

    private Item save(boolean enabled, Long expectedVersion) {
        if (!available) throw new ResponseStatusException(HttpStatus.CONFLICT, "此部署没有协议验证台运行依赖");
        lock.writeLock().lock();
        try {
            Item previous = current();
            if (expectedVersion != null && previous.version() != expectedVersion) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "运行设置已变更，请刷新");
            }
            if (previous.value() == enabled && previous.version() > 0) return previous;
            var saved = runtime.compareAndSet(DEFINITION, enabled, previous.version()).orElseThrow(
                () -> new ResponseStatusException(HttpStatus.CONFLICT, "运行设置已变更，请刷新"));
            // Persist off before releasing work, so an error cannot reopen the administrative gate.
            if (previous.value() && !enabled) {
                if (managed != null) managed.disable();
                keepalive.ifAvailable(s -> s.setAuto(false, 30));
                media.ifAvailable(LabMediaPushService::stop);
                sip.ifAvailable(c -> c.register(0));
            }
            return new Item(DEFINITION.id(), "BOOLEAN", enabled, saved.version(), "DATABASE", saved.updatedAt());
        } catch (DataAccessException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "协议验证台设置未能保存");
        } finally {
            lock.writeLock().unlock();
        }
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> error(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(error.getStatusCode().value(), error.getReason()));
    }

    private ResponseEntity<AjaxResult<Status>> result() { return result(new Status(available, active())); }

    private ResponseEntity<AjaxResult<Status>> result(Status status) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(status));
    }

    public void requireAdmin(String token) {
        if (!VisionController.canManage(auth, token)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅站点管理员");
        }
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new AsyncHandlerInterceptor() {
            @Override public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
                lock.readLock().lock();
                try {
                    requireAdmin(req.getHeader("Authorization"));
                    if (!active()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "协议验证台已关闭");
                    req.setAttribute(READ_LOCK, Boolean.TRUE);
                    return true;
                } catch (ResponseStatusException denied) {
                    lock.readLock().unlock();
                    res.setStatus(denied.getStatusCode().value());
                    res.setContentType("application/json;charset=UTF-8");
                    res.setHeader("Cache-Control", "no-store");
                    try { res.getWriter().write("{\"code\":" + denied.getStatusCode().value() + ",\"msg\":\"Protocol lab unavailable\"}"); }
                    catch (IOException ignored) { }
                    return false;
                } catch (RuntimeException failure) {
                    lock.readLock().unlock();
                    throw failure;
                }
            }
            @Override public void afterCompletion(HttpServletRequest req, HttpServletResponse res, Object handler, Exception failure) {
                release(req);
            }
            @Override public void afterConcurrentHandlingStarted(HttpServletRequest req, HttpServletResponse res, Object handler) {
                release(req);
            }
            private void release(HttpServletRequest req) {
                if (req.getAttribute(READ_LOCK) != null) {
                    req.removeAttribute(READ_LOCK);
                    lock.readLock().unlock();
                }
            }
        }).addPathPatterns("/api/v1/lab/client/**");
    }
}
