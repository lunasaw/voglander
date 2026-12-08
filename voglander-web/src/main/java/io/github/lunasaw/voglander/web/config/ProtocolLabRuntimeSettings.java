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
import java.nio.file.StandardCopyOption;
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
    private final boolean available;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock(true);
    private static final String READ_LOCK = ProtocolLabRuntimeSettings.class.getName() + ".readLock";

    public ProtocolLabRuntimeSettings(AuthService auth, ObjectProvider<LabMediaPushService> media,
        ObjectProvider<LabKeepaliveScheduler> keepalive, ObjectProvider<LabSipClient> sip,
        @Value("${voglander.protocol-lab.enabled:false}") boolean available, @Value("${user.home}") String home) {
        this.auth = auth;
        this.media = media;
        this.keepalive = keepalive;
        this.sip = sip;
        this.available = available;
        this.flag = Path.of(home, ".voglander", "protocol-lab-enabled");
    }

    public record Status(boolean available, boolean enabled) {}
    public record Setting(Boolean enabled) {}

    public boolean active() {
        if (!available) return false;
        try {
            return Files.notExists(flag) || "true".equals(Files.readString(flag).strip());
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "协议验证台设置暂不可读");
        }
    }

    // Used by the reverse proxy to revalidate lab requests against the production user store.
    @GetMapping("/access")
    public ResponseEntity<Void> access(@RequestHeader(value="Authorization", required=false) String token) {
        checkAdmin(token);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping
    public ResponseEntity<AjaxResult<Status>> read(@RequestHeader(value="Authorization", required=false) String token) {
        checkAdmin(token);
        return result();
    }

    @PutMapping
    public ResponseEntity<AjaxResult<Status>> update(@RequestHeader(value="Authorization", required=false) String token,
        @RequestBody Setting setting) {
        checkAdmin(token);
        if (setting.enabled() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "必须指定启用状态");
        if (!available) throw new ResponseStatusException(HttpStatus.CONFLICT, "此部署没有协议验证台运行依赖");
        lock.writeLock().lock();
        try {
            if (active() != setting.enabled()) {
                write(setting.enabled());
                if (!setting.enabled()) {
                    // Persist off before releasing work, so errors cannot reopen the entry point.
                    if (managed != null) managed.disable();
                    keepalive.ifAvailable(s -> s.setAuto(false, 30));
                    media.ifAvailable(LabMediaPushService::stop);
                    sip.ifAvailable(c -> c.register(0));
                }
            }
            return result();
        } finally {
            lock.writeLock().unlock();
        }
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> error(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).cacheControl(CacheControl.noStore())
            .body(AjaxResult.error(error.getStatusCode().value(), error.getReason()));
    }

    private ResponseEntity<AjaxResult<Status>> result() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(AjaxResult.success(new Status(available, active())));
    }

    private void checkAdmin(String token) {
        if (!VisionController.canManage(auth, token)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅站点管理员");
        }
    }

    private void write(boolean enabled) {
        Path temporary = null;
        try {
            Files.createDirectories(flag.getParent());
            temporary = Files.createTempFile(flag.getParent(), "protocol-lab-", ".tmp");
            Files.writeString(temporary, Boolean.toString(enabled));
            Files.move(temporary, flag, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "协议验证台设置未能保存");
        } finally {
            if (temporary != null) try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
        }
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new AsyncHandlerInterceptor() {
            @Override public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
                lock.readLock().lock();
                try {
                    checkAdmin(req.getHeader("Authorization"));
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
