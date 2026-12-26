package io.github.lunasaw.voglander.service.event;

import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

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
        return readWithCurrentScope(principal, false, scope -> {
            DeviceEventQueryDTO scopedQuery = new DeviceEventQueryDTO(
                scope.siteId(), query.deviceId(), query.channelId(), query.protocol(), query.eventType(),
                query.eventMode(), query.status(), query.fromMs(), query.toMs(), query.page(), query.size());
            return deviceEventManager.queryAuthorizedPage(scopedQuery, scope);
        });
    }

    public DeviceEventDTO getById(SessionPrincipal principal, String eventId) {
        Optional<DeviceEventDTO> result = readWithCurrentScope(principal, true, scope -> {
            if (eventId == null || eventId.isBlank()) {
                throw new IllegalArgumentException("eventId must not be blank");
            }
            return deviceEventManager.getAuthorizedEvent(eventId, scope);
        });
        return result.orElseThrow(() -> new NoSuchElementException("事件不存在"));
    }

    // Re-read once for a new scope. Filtering a stale page in memory would still leak its total.
    private <T> T readWithCurrentScope(SessionPrincipal principal, boolean detail, Function<AuthorizedScope, T> read) {
        AuthorizedScope before = requireScope(principal, detail);
        for (int attempt = 0; attempt < 2; attempt++) {
            T result = read.apply(before);
            AuthorizedScope after = requireScope(principal, detail);
            if (before.equals(after)) {
                return result;
            }
            if (!before.siteId().equals(after.siteId())) {
                break;
            }
            before = after;
        }
        throw denied(detail);
    }

    private AuthorizedScope requireScope(SessionPrincipal principal, boolean detail) {
        if (principal == null || !authorizer.isSessionActive(principal)) {
            throw new EventSessionUnauthorizedException("未登录或 token 已过期");
        }
        String siteId = sourceRegistry.currentSiteId().orElseThrow(() -> denied(detail));
        AuthorizedScope scope = authorizer.resolveQueryScope(principal, REQUIRED_PERMISSION, siteId);
        if (scope == null || scope.mode() == ScopeMode.DENIED || !siteId.equals(scope.siteId())) {
            if (!authorizer.isSessionActive(principal)) {
                throw new EventSessionUnauthorizedException("未登录或 token 已过期");
            }
            throw denied(detail && authorizer.hasActivePermission(principal, REQUIRED_PERMISSION));
        }
        return scope;
    }

    private static RuntimeException denied(boolean hideExistence) {
        return hideExistence ? new NoSuchElementException("事件不存在") : new SecurityException("无权限执行此操作");
    }

    public List<DeviceEventTypeInfo> listTypes() {
        return V1_TYPES;
    }
}
