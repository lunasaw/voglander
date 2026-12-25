package io.github.lunasaw.voglander.service.event;

import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;

import org.springframework.stereotype.Service;

import io.github.lunasaw.voglander.client.domain.event.DeviceEventDTO;
import io.github.lunasaw.voglander.client.domain.event.DeviceEventPageDTO;
import io.github.lunasaw.voglander.client.domain.event.DeviceEventQueryDTO;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.AuthorizedScope;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.ScopeMode;
import io.github.lunasaw.voglander.client.service.event.EventResourceAuthorizer.SessionPrincipal;
import io.github.lunasaw.voglander.client.service.event.EventSourceRegistry;
import io.github.lunasaw.voglander.common.enums.event.DeviceEventModeEnum;
import io.github.lunasaw.voglander.common.event.DeviceEventCommittedAppEvent;
import io.github.lunasaw.voglander.manager.event.DeviceEventManager;

/**
 * Read-only query service for Device Perception Events V1.0 (§03, §06).
 * Combines site identity resolution, session + active-role + historical registration ACL authorization,
 * and authorized page/detail/types queries without leaking persistence types.
 */
@Service
public class DeviceEventQueryService {

    public static final String REQUIRED_PERMISSION = "Device:Device:Query";

    private static final List<DeviceEventTypeInfo> V1_TYPES = List.of(
        new DeviceEventTypeInfo(
            DeviceEventCommittedAppEvent.MOTION_DETECTED_EVENT_TYPE,
            DeviceEventCommittedAppEvent.MOTION_DETECTED_EVENT_NAME,
            List.of(DeviceEventModeEnum.INSTANT.name(), DeviceEventModeEnum.DURATION.name())
        )
    );

    public record DeviceEventTypeInfo(String eventType, String eventName, List<String> modes) {
        public DeviceEventTypeInfo {
            if (eventType == null || eventType.isBlank()) {
                throw new IllegalArgumentException("eventType must not be blank");
            }
            if (eventName == null || eventName.isBlank()) {
                throw new IllegalArgumentException("eventName must not be blank");
            }
            modes = modes == null ? List.of() : List.copyOf(modes);
        }
    }

    private final EventSourceRegistry sourceRegistry;
    private final EventResourceAuthorizer authorizer;
    private final DeviceEventManager deviceEventManager;

    public DeviceEventQueryService(EventSourceRegistry sourceRegistry,
                                   EventResourceAuthorizer authorizer,
                                   DeviceEventManager deviceEventManager) {
        this.sourceRegistry = Objects.requireNonNull(sourceRegistry, "sourceRegistry must not be null");
        this.authorizer = Objects.requireNonNull(authorizer, "authorizer must not be null");
        this.deviceEventManager = Objects.requireNonNull(deviceEventManager, "deviceEventManager must not be null");
    }

    public DeviceEventPageDTO page(SessionPrincipal principal, DeviceEventQueryDTO query) {
        Objects.requireNonNull(query, "query must not be null");
        if (principal == null || !authorizer.isSessionActive(principal)) {
            throw new EventSessionUnauthorizedException("未登录或 token 已过期");
        }
        Optional<String> siteIdOpt = sourceRegistry.currentSiteId();
        if (siteIdOpt.isEmpty()) {
            // Fail closed when site identity is unavailable (§02 / §06).
            throw new SecurityException("无权限执行此操作");
        }
        String siteId = siteIdOpt.get();
        AuthorizedScope scope = authorizer.resolveQueryScope(principal, REQUIRED_PERMISSION, siteId);
        if (scope == null || scope.mode() == ScopeMode.DENIED) {
            throw new SecurityException("无权限执行此操作");
        }
        DeviceEventQueryDTO scopedQuery = new DeviceEventQueryDTO(
            siteId,
            query.deviceId(),
            query.channelId(),
            query.protocol(),
            query.eventType(),
            query.eventMode(),
            query.status(),
            query.fromMs(),
            query.toMs(),
            query.page(),
            query.size()
        );
        return deviceEventManager.queryAuthorizedPage(scopedQuery, scope);
    }

    public DeviceEventDTO getById(SessionPrincipal principal, String eventId) {
        if (principal == null || !authorizer.isSessionActive(principal)) {
            throw new EventSessionUnauthorizedException("未登录或 token 已过期");
        }
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("eventId must not be blank");
        }
        Optional<String> siteIdOpt = sourceRegistry.currentSiteId();
        if (siteIdOpt.isEmpty()) {
            throw new NoSuchElementException("事件不存在");
        }
        AuthorizedScope scope = authorizer.resolveQueryScope(principal, REQUIRED_PERMISSION, siteIdOpt.get());
        if (scope == null || scope.mode() == ScopeMode.DENIED) {
            // Missing or out-of-scope events uniformly return 404 / 404 (§06).
            throw new NoSuchElementException("事件不存在");
        }
        return deviceEventManager.getAuthorizedEvent(eventId, scope)
            .orElseThrow(() -> new NoSuchElementException("事件不存在"));
    }

    public List<DeviceEventTypeInfo> listTypes() {
        return V1_TYPES;
    }
}
