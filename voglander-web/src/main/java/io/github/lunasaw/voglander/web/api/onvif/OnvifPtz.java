package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.client.PtzClient;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Routes a registered camera and explicit media profile to the published Java SDK. */
@Component
class OnvifPtz {
    private static final int MAX_ENDPOINTS = 256;
    private static final long ENDPOINT_TTL = Duration.ofMinutes(5).toNanos();
    private static final Duration MOVE_TIMEOUT = Duration.ofSeconds(1);
    private record Route(URI endpoint, long observedAt) {}

    private final OnvifNetwork network;
    private final OnvifClient transport = new OnvifClient(Duration.ofMillis(3500));
    private final Map<URI, Route> routes = new LinkedHashMap<>(32, .75f, true);

    OnvifPtz(OnvifNetwork network) { this.network = network; }

    PtzClient.Status status(String endpoint, String profile, OnvifSoap.Credentials auth) {
        return execute(endpoint, profile, auth, PtzClient::status);
    }

    List<PtzClient.Preset> presets(String endpoint, String profile, OnvifSoap.Credentials auth) {
        return execute(endpoint, profile, auth, PtzClient::presets);
    }

    void move(String endpoint, String profile, OnvifSoap.Credentials auth, String mode, Double pan, Double tilt, Double zoom) {
        if (mode == null) throw invalid("请选择移动模式");
        double x = axis(pan), y = axis(tilt), z = axis(zoom);
        if ("continuous".equals(mode) && x == 0 && y == 0 && z == 0) throw invalid("请选择移动方向");
        if ("absolute".equals(mode) && z < 0) throw invalid("绝对变倍应在 0 到 1 之间");
        var coordinates = new PtzClient.Vector(x, y, z);
        execute(endpoint, profile, auth, (client, token, credentials) -> {
            switch (mode) {
                case "absolute" -> client.absoluteMove(token, coordinates, credentials);
                case "relative" -> client.relativeMove(token, coordinates, credentials);
                case "continuous" -> client.continuousMove(token, coordinates, MOVE_TIMEOUT, credentials);
                default -> throw invalid("无效的移动模式");
            }
            return null;
        });
    }

    void stop(String endpoint, String profile, OnvifSoap.Credentials auth) {
        execute(endpoint, profile, auth, (client, token, credentials) -> {
            client.stop(token, true, true, credentials);
            return null;
        });
    }

    String setPreset(String endpoint, String profile, OnvifSoap.Credentials auth, String name, String existingToken) {
        String label = shortText(name == null ? null : name.strip(), 64, "预置点名称需在 1 到 64 字符之间");
        if (existingToken != null) shortText(existingToken, 256, "无效的预置点");
        return execute(endpoint, profile, auth, (client, token, credentials) ->
            client.setPreset(token, label, existingToken, credentials));
    }

    void gotoPreset(String endpoint, String profile, OnvifSoap.Credentials auth, String preset) {
        String destination = shortText(preset, 256, "无效的预置点");
        execute(endpoint, profile, auth, (client, token, credentials) -> {
            client.gotoPreset(token, destination, credentials);
            return null;
        });
    }

    void deletePreset(String endpoint, String profile, OnvifSoap.Credentials auth, String preset) {
        String destination = shortText(preset, 256, "无效的预置点");
        execute(endpoint, profile, auth, (client, token, credentials) -> {
            client.removePreset(token, destination, credentials);
            return null;
        });
    }

    private static double axis(Double value) {
        if (value == null || !Double.isFinite(value) || value < -1 || value > 1) throw invalid("云台坐标应在 -1 到 1 之间");
        return value;
    }

    private static String shortText(String value, int maxLength, String reason) {
        if (value == null || value.isBlank() || value.length() > maxLength || value.codePoints().anyMatch(Character::isISOControl)) {
            throw invalid(reason);
        }
        return value;
    }

    @FunctionalInterface
    private interface Operation<T> {
        T run(PtzClient client, String profile, OnvifClient.Credentials credentials) throws IOException, InterruptedException;
    }

    private <T> T execute(String address, String profile, OnvifSoap.Credentials auth, Operation<T> operation) {
        URI device = network.device(address);
        String token = shortText(profile, 256, "请选择具体的 ONVIF 媒体配置");
        if ("@zlm-default".equals(token)) throw invalid("请选择具体的 ONVIF 媒体配置");
        try {
            var credentials = auth == null || auth.username() == null || auth.username().isBlank() ? null :
                new OnvifClient.Credentials(auth.username(), auth.password() == null ? "" : auth.password());
            URI endpoint = endpoint(device, credentials);
            return operation.run(new PtzClient(transport, endpoint), token, credentials);
        } catch (OnvifClient.OnvifException ex) {
            invalidate(device);
            if (ex.status() == 401 || ex.status() == 403 || "Camera authentication denied".equals(ex.getMessage())) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "设备拒绝认证，请检查账号、密码和设备时钟");
            }
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "设备拒绝云台操作或未返回有效响应；请核对媒体配置与设备能力");
        } catch (HttpTimeoutException ex) {
            invalidate(device);
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "等待设备响应超时，操作结果未知，请先刷新状态");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "ONVIF 云台操作已中断");
        } catch (IOException ex) {
            invalidate(device);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "未收到设备的有效响应，操作结果未知，请先刷新状态");
        } catch (IllegalArgumentException ex) {
            throw invalid("设备请求参数无效");
        }
    }

    private URI endpoint(URI device, OnvifClient.Credentials credentials) throws IOException, InterruptedException {
        synchronized (routes) {
            Route entry = routes.get(device);
            if (entry != null && System.nanoTime() - entry.observedAt() < ENDPOINT_TTL) return entry.endpoint();
        }
        URI advertised = transport.services(device, credentials).get(PtzClient.SERVICE);
        if (advertised == null) throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED, "设备未声明 ONVIF 云台服务");
        URI endpoint = network.media(device, advertised.toString());
        synchronized (routes) {
            routes.put(device, new Route(endpoint, System.nanoTime()));
            if (routes.size() > MAX_ENDPOINTS) routes.remove(routes.keySet().iterator().next());
        }
        return endpoint;
    }

    private void invalidate(URI device) { synchronized (routes) { routes.remove(device); } }

    private static ResponseStatusException invalid(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }
}
