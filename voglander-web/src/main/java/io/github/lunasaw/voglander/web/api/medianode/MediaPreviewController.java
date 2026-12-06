package io.github.lunasaw.voglander.web.api.medianode;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.SocketTimeoutException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Semaphore;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Authenticated browser preview of an existing stream on a configured, enabled ZLM node. */
@Slf4j
@RestController
@RequestMapping("/api/v1/media-preview")
@RequiredArgsConstructor
public class MediaPreviewController {
    private static final int SDP_LIMIT = 32768;
    // A FLV stream holds a servlet connection for its duration; reserve capacity for login/SIP APIs.
    private final Semaphore flvSlots = new Semaphore(16);
    private final MediaNodeManager nodes;
    private final AuthService auth;

    public record Offer(String sdp) {}

    @GetMapping("/flv")
    public void flv(@RequestHeader(value = "Authorization", required = false) String authorization,
                    @RequestParam String node, @RequestParam String vhost, @RequestParam String app,
                    @RequestParam String stream, HttpServletResponse response) throws IOException {
        authorize(authorization, app);
        URI upstream = upstream(node, vhost, app, stream, false);
        if (!flvSlots.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "实时预览连接已满");
        }
        HttpURLConnection connection = null;
        try {
            connection = connect(upstream, 12000);
            int status = connection.getResponseCode();
            if (status != 200) {
                throw originError(status);
            }
            var type = connection.getContentType();
            if (type == null || !type.toLowerCase(java.util.Locale.ROOT).startsWith("video/x-flv")) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "媒体节点未返回 FLV 流");
            }
            response.setContentType("video/x-flv");
            response.setHeader("Cache-Control", "no-store");
            response.setHeader("X-Accel-Buffering", "no");
            response.setHeader("X-Content-Type-Options", "nosniff");
            try (var source = connection.getInputStream()) {
                var target = response.getOutputStream();
                byte[] bytes = new byte[16 * 1024];
                for (int size; (size = source.read(bytes)) != -1;) {
                    target.write(bytes, 0, size);
                    target.flush();
                }
            }
        } catch (IOException e) {
            if (!response.isCommitted()) {
                throw transportError("媒体节点未返回 FLV 流", e);
            }
            // A user changing formats/closing the dialog normally cancels a streaming request.
            log.debug("FLV preview stream ended: {}", e.getClass().getSimpleName());
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
            flvSlots.release();
        }
    }

    @PostMapping("/webrtc")
    public AjaxResult<String> webRtc(@RequestHeader(value = "Authorization", required = false) String authorization,
                                    @RequestParam String node, @RequestParam String vhost, @RequestParam String app,
                                    @RequestParam String stream, @RequestBody Offer offer) {
        authorize(authorization, app);
        var bytes = offer.sdp() == null ? new byte[0] : offer.sdp().getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0 || bytes.length > SDP_LIMIT || !offer.sdp().startsWith("v=0")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效的 WebRTC 请求");
        }
        URI upstream = upstream(node, vhost, app, stream, true);
        HttpURLConnection connection = null;
        try {
            connection = connect(upstream, 8000);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/sdp");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(bytes.length);
            try (var request = connection.getOutputStream()) {
                request.write(bytes);
            }
            int status = connection.getResponseCode();
            if (status != 201) {
                throw originError(status);
            }
            try (var body = connection.getInputStream()) {
                byte[] answer = body.readNBytes(SDP_LIMIT + 1);
                String sdp = new String(answer, StandardCharsets.UTF_8);
                if (answer.length > SDP_LIMIT || !sdp.startsWith("v=0")) {
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "媒体节点返回的协商结果无效");
                }
                return AjaxResult.success((String) null, sdp);
            }
        } catch (IOException e) {
            throw transportError("媒体节点未完成 WebRTC 协商", e);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    // The application-wide JSON advice treats unchecked exceptions as HTTP 200.
    // Do not let a streaming client interpret latency, authorization or capacity errors as video.
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<AjaxResult<Void>> previewError(ResponseStatusException error) {
        var result = ResponseEntity.status(error.getStatusCode()).cacheControl(CacheControl.noStore());
        if (error.getStatusCode().value() == HttpStatus.SERVICE_UNAVAILABLE.value()) {
            result.header(HttpHeaders.RETRY_AFTER, "2");
        }
        return result.body(AjaxResult.error(error.getStatusCode().value(), error.getReason()));
    }

    private ResponseStatusException transportError(String reason, IOException cause) {
        return cause instanceof SocketTimeoutException
            ? new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "媒体节点响应超时", cause)
            : new ResponseStatusException(HttpStatus.BAD_GATEWAY, reason, cause);
    }

    private HttpURLConnection connect(URI endpoint, int timeoutMs) throws IOException {
        var connection = (HttpURLConnection) endpoint.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(timeoutMs);
        return connection;
    }

    private void authorize(String header, String app) {
        // Deliberately require a bearer header: do not expose tokens through URLs, logs or referrers.
        var user = header != null && header.startsWith("Bearer ") ? auth.getUserByToken(header.substring(7)) : null;
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请登录后观看");
        }
        if ("onvif-cloud".equals(app) || "onvif-cloud-lab".equals(app)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "此流仅用于云端录像");
        }
        var permissions = user.getPermissions();
        boolean allowed = permissions != null && ("onvif-preview".equals(app)
            ? permissions.contains("Media:Onvif:List") && permissions.contains("Media:Onvif:Operate")
            : permissions.contains("Media:List:Query") || permissions.contains("Media:StreamProxy:Play"));
        if (!allowed) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无媒体预览权限");
        }
    }

    private URI upstream(String node, String vhost, String app, String stream, boolean webrtc) {
        if (!segment(node, 128) || !segment(vhost, 160) || !segment(app, 80) || !segment(stream, 160)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效的媒体标识");
        }
        var selected = nodes.getDTOByServerId(node);
        if (selected == null || !Boolean.TRUE.equals(selected.getEnabled())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "媒体节点不存在或未启用");
        }
        try {
            URI origin = new URI(selected.getHost());
            String scheme = origin.getScheme();
            if (!("http".equals(scheme) || "https".equals(scheme)) || origin.getHost() == null
                || origin.getUserInfo() != null || origin.getQuery() != null || origin.getFragment() != null
                || !(origin.getPath().isEmpty() || "/".equals(origin.getPath()))) {
                throw new URISyntaxException("", "invalid configured node origin");
            }
            String path = webrtc ? "/index/api/whep" : "/" + app + "/" + stream + ".live.flv";
            String query = "vhost=" + vhost + (webrtc ? "&app=" + app + "&stream=" + stream : "");
            return new URI(scheme, null, origin.getHost(), origin.getPort(), path, query, null);
        } catch (URISyntaxException | NullPointerException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "媒体节点地址配置无效");
        }
    }

    static boolean segment(String text, int maxLength) {
        return text != null && text.length() <= maxLength && text.matches("[A-Za-z0-9_.-]+")
            && !text.equals(".") && !text.equals("..");
    }

    private ResponseStatusException originError(int status) {
        return status == 404
            ? new ResponseStatusException(HttpStatus.NOT_FOUND, "媒体流未就绪或已结束")
            : new ResponseStatusException(HttpStatus.BAD_GATEWAY, "媒体节点拒绝预览");
    }
}
