package io.github.lunasaw.voglander.web.api.medianode;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Objects;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.zlm.api.ZlmRestService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/media-node-capabilities")
@RequiredArgsConstructor
public class MediaNodeCapabilitiesController {

    private final MediaNodeManager mediaNodeManager;

    @GetMapping("/{serverId}")
    public AjaxResult<List<String>> getCapabilities(@PathVariable("serverId") String serverId) {
        var node = mediaNodeManager.getDTOByServerId(serverId);
        if (node == null || !Boolean.TRUE.equals(node.getEnabled())) {
            return AjaxResult.error(404, "媒体节点不存在或未启用");
        }
        try {
            var result = ZlmRestService.getApiList(node.getHost(), node.getSecret());
            if (result != null && Integer.valueOf(0).equals(result.getCode()) && result.getData() != null) {
                return AjaxResult.success(result.getData().stream().filter(Objects::nonNull)
                    .filter(path -> path.startsWith("/index/api/")).distinct().sorted().toList());
            }
        } catch (RuntimeException ignored) {
            // A transport exception can include the server credential in its request URL.
        }
        return AjaxResult.error(502, "无法读取该媒体节点的 API 能力");
    }

    /**
     * Returns only read-only counts for an existing node. Do not forward or display
     * upstream session records, network addresses, or credentials.
     */
    @GetMapping("/{serverId}/protocols")
    public AjaxResult<ProtocolStatus> getProtocols(@PathVariable("serverId") String serverId) {
        var node = mediaNodeManager.getDTOByServerId(serverId);
        if (node == null || !Boolean.TRUE.equals(node.getEnabled())) {
            return AjaxResult.error(404, "媒体节点不存在或未启用");
        }
        Set<String> paths;
        try {
            var result = ZlmRestService.getApiList(node.getHost(), node.getSecret());
            if (result == null || !Integer.valueOf(0).equals(result.getCode()) || result.getData() == null) {
                return AjaxResult.error(502, "无法读取该媒体节点的 API 能力");
            }
            paths = new HashSet<>(result.getData());
        } catch (RuntimeException ignored) {
            return AjaxResult.error(502, "无法读取该媒体节点的 API 能力");
        }
        return AjaxResult.success(new ProtocolStatus(
            count(node, paths, "/index/api/listRtpServer"),
            count(node, paths, "/index/api/listWebrtcRooms"),
            count(node, paths, "/index/api/listWebrtcRoomKeepers"),
            paths.contains("/index/api/listRtpSender"),
            paths.contains("/index/api/searchOnvifDevice"),
            paths.contains("/index/api/getStreamUrl")));
    }

    private static ProtocolCount count(MediaNodeDTO node, Set<String> paths, String path) {
        if (!paths.contains(path)) {
            return new ProtocolCount("unsupported", null);
        }
        try {
            var response = JSON.parseObject(ZlmRestService.doApi(node.getHost(), node.getSecret(), path, new HashMap<>()));
            if (response != null && Integer.valueOf(0).equals(response.getInteger("code"))) {
                Object data = response.get("data");
                if (data == null || data instanceof List<?>) {
                    return new ProtocolCount("available", data == null ? 0 : ((List<?>) data).size());
                }
            }
        } catch (RuntimeException ignored) {
            // Never surface the upstream response or exception, which can include credentials.
        }
        return new ProtocolCount("unavailable", null);
    }

    public record ProtocolCount(String status, Integer count) {}

    public record ProtocolStatus(ProtocolCount rtpReceivers,
        ProtocolCount webrtcRooms, ProtocolCount webrtcRoomKeepers, boolean rtpSenderQuery, boolean onvifDiscovery, boolean onvifStreamUri) {}
}
