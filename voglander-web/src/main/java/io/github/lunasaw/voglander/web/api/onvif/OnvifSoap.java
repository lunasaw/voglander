package io.github.lunasaw.voglander.web.api.onvif;

import io.github.lunasaw.onvif.client.OnvifClient;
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

/** Application adapter: address policy, session metadata and API error mapping. Wire protocol lives in Onvif-Proxy. */
@Component
public class OnvifSoap {
    private static final int MAX_ENDPOINTS = 256;
    private static final long ENDPOINT_TTL = Duration.ofMinutes(5).toNanos();

    record Credentials(String username, String password) {
        @Override public String toString() { return "ONVIF credentials (redacted)"; }
    }
    record Profile(String token, String name, String codec, String width, String height, String fps) {}
    record Information(String manufacturer, String model, String firmware, String serial, List<Profile> profiles) {}
    private record CachedMedia(URI endpoint, long created) {}

    private final OnvifNetwork network;
    private final OnvifClient client = new OnvifClient(Duration.ofMillis(3500));
    private final Map<URI, CachedMedia> media = new LinkedHashMap<>(32, 0.75f, true);

    OnvifSoap(OnvifNetwork network) { this.network = network; }

    OnvifClient.DeviceInfo identity(URI input, Credentials credentials) {
        URI device = network.device(input.toString());
        try {
            return client.deviceInformation(device, sdkCredentials(credentials));
        } catch (OnvifClient.OnvifException ex) {
            if (ex.status() == 401 || ex.status() == 403 || "Camera authentication denied".equals(ex.getMessage())) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "设备拒绝认证");
            }
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "设备返回了无效的 ONVIF 响应");
        } catch (java.net.ConnectException | HttpTimeoutException ex) {
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "ONVIF 设备无法连接");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "ONVIF 操作已中断");
        } catch (IOException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "ONVIF 连接未返回有效响应");
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "设备请求参数无效");
        }
    }

    Information inspect(URI input, Credentials credentials) {
        URI device = network.device(input.toString());
        return invoke(() -> {
            var auth = sdkCredentials(credentials);
            var info = client.deviceInformation(device, auth);
            var session = client.open(device, auth);
            URI address = network.media(device, session.mediaEndpoint().toString());
            var profiles = session.profiles().stream().map(p -> new Profile(p.token(), p.name(), p.codec(),
                p.width(), p.height(), p.fps())).toList();
            remember(device, address);
            return new Information(info.manufacturer(), info.model(), info.firmware(), info.serial(), profiles);
        });
    }

    URI stream(URI input, String token, Credentials credentials) {
        URI device = network.device(input.toString());
        if (token == null || token.isBlank() || token.length() > 256) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择媒体配置");
        }
        return invoke(() -> {
            var auth = sdkCredentials(credentials);
            URI endpoint = cached(device);
            if (endpoint == null) {
                endpoint = network.media(device, client.mediaService(device, auth).toString());
                remember(device, endpoint);
            }
            try {
                return network.rtsp(device, client.streamUri(endpoint, token, auth).toString());
            } catch (IOException failure) {
                synchronized (media) {
                    media.remove(device);
                }
                throw failure;
            }
        });
    }

    private URI cached(URI device) {
        synchronized (media) {
            var entry = media.get(device);
            return entry == null || System.nanoTime() - entry.created() >= ENDPOINT_TTL ? null : entry.endpoint();
        }
    }

    private void remember(URI device, URI address) {
        synchronized (media) {
            media.put(device, new CachedMedia(address, System.nanoTime()));
            if (media.size() > MAX_ENDPOINTS) media.remove(media.keySet().iterator().next());
        }
    }

    private static OnvifClient.Credentials sdkCredentials(Credentials input) {
        if (input == null || input.username() == null || input.username().isBlank()) return null;
        return new OnvifClient.Credentials(input.username(), input.password() == null ? "" : input.password());
    }

    @FunctionalInterface
    private interface Call<T> { T run() throws IOException, InterruptedException; }

    private static <T> T invoke(Call<T> call) {
        try {
            return call.run();
        } catch (OnvifClient.OnvifException ex) {
            if (ex.status() == 401 || ex.status() == 403 || "Camera authentication denied".equals(ex.getMessage())) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "设备拒绝认证，请检查账号、密码和设备时钟");
            }
            if ("Device did not advertise a Media1 service".equals(ex.getMessage())) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "设备未提供 ONVIF Media1 服务");
            }
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "ONVIF 设备未返回有效响应");
        } catch (HttpTimeoutException ex) {
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "等待 ONVIF 设备响应超时");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "ONVIF 操作已中断");
        } catch (IOException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "ONVIF 设备未返回有效响应");
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "设备请求参数无效");
        }
    }
}
