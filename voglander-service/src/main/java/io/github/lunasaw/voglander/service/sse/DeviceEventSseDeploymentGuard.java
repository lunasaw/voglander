package io.github.lunasaw.voglander.service.sse;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/**
 * Startup and runtime deployment guard for Device Perception Event V1.0 SSE (§06, E30).
 * <p>
 * Multi-node deployments ({@code voglander.event.deployment-mode=multi-node}) with device event SSE
 * enabled ({@code voglander.event.sse.enabled=true}, default) MUST run {@code sse.type=redis}
 * ({@link RedisBackedSseEventBus}). Using {@code sse.type=local} in multi-node mode fails fast at
 * startup so cross-node subscribers cannot silently miss frames. Single-node deployments
 * ({@code single-node}, default) explicitly permit {@code sse.type=local} and {@code sse.type=redis}.
 * </p>
 */
@Slf4j
@Component
public class DeviceEventSseDeploymentGuard implements InitializingBean {

    public static final String MODE_SINGLE_NODE = "single-node";
    public static final String MODE_MULTI_NODE = "multi-node";
    public static final String SSE_TYPE_LOCAL = "local";
    public static final String SSE_TYPE_REDIS = "redis";

    private final String deploymentMode;
    private final String sseType;
    private final boolean eventSseEnabled;
    private final SseEventBus sseEventBus;

    @Autowired
    public DeviceEventSseDeploymentGuard(
            @Value("${voglander.event.deployment-mode:single-node}") String deploymentMode,
            @Value("${sse.type:local}") String sseType,
            @Value("${voglander.event.sse.enabled:true}") boolean eventSseEnabled,
            @Autowired(required = false) SseEventBus sseEventBus) {
        this.deploymentMode = deploymentMode == null ? "" : deploymentMode.trim();
        this.sseType = sseType == null ? "" : sseType.trim();
        this.eventSseEnabled = eventSseEnabled;
        this.sseEventBus = sseEventBus;
    }

    @Override
    public void afterPropertiesSet() {
        verifyStartupConfiguration();
    }

    public void verifyStartupConfiguration() {
        boolean singleNode = MODE_SINGLE_NODE.equalsIgnoreCase(deploymentMode);
        boolean multiNode = MODE_MULTI_NODE.equalsIgnoreCase(deploymentMode);
        if (!singleNode && !multiNode) {
            throw new IllegalStateException(
                "Invalid voglander.event.deployment-mode='" + deploymentMode
                    + "'; expected '" + MODE_SINGLE_NODE + "' or '" + MODE_MULTI_NODE + "'");
        }
        if (multiNode && eventSseEnabled) {
            boolean redisConfigured = SSE_TYPE_REDIS.equalsIgnoreCase(sseType);
            boolean nonRedisBusActive = sseEventBus != null && !(sseEventBus instanceof RedisBackedSseEventBus);
            if (!redisConfigured || nonRedisBusActive) {
                throw new IllegalStateException(
                    "Multi-node deployment with device event SSE enabled requires sse.type=redis "
                        + "(RedisBackedSseEventBus); refused unsafe configuration: "
                        + "deploymentMode=" + deploymentMode
                        + ", sse.type=" + sseType
                        + ", activeBus=" + (sseEventBus == null ? "none" : sseEventBus.getClass().getSimpleName()));
            }
            log.info("Device perception event SSE multi-node deployment guard passed (sse.type=redis)");
        }
    }

    public boolean isEventSsePermitted() {
        if (!eventSseEnabled) {
            return false;
        }
        if (MODE_MULTI_NODE.equalsIgnoreCase(deploymentMode)) {
            return SSE_TYPE_REDIS.equalsIgnoreCase(sseType)
                && (sseEventBus == null || sseEventBus instanceof RedisBackedSseEventBus);
        }
        return MODE_SINGLE_NODE.equalsIgnoreCase(deploymentMode);
    }

    public String getDeploymentMode() {
        return deploymentMode;
    }

    public String getSseType() {
        return sseType;
    }

    public boolean isEventSseEnabled() {
        return eventSseEnabled;
    }
}
