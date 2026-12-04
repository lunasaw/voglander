package io.github.lunasaw.voglander.web.api.medianode;

import java.util.List;
import java.util.Objects;

import io.github.lunasaw.voglander.common.domain.AjaxResult;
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
}
