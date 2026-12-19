package io.github.lunasaw.voglander.service.recording;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.RecordingPlanManager.Run;
import io.github.lunasaw.voglander.manager.manager.RecordingPlanManager.Source;
import io.github.lunasaw.zlm.api.ZlmRestService;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** The recorder never targets the camera preview, manual MP4 recorder or the GB RTP stream. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = {"voglander.recording-plans.enabled", "voglander.task.runtime-enabled"}, havingValue = "true")
@ConditionalOnProperty(name = "voglander.task.enabled", havingValue = "true", matchIfMissing = true)
public class PlanRecorder {
    private static final String VHOST = "__defaultVhost__";
    private static final String APP = "record-plan";
    private final MediaNodeManager nodes;

    Run identify(long planId, Source source, String id, String server, String live, String acquisition) {
        var node = node(server);
        return new Run(id, planId, live, acquisition, server, node.getId(), stream(server, source, id), false);
    }

    private static String stream(String server, Source source, String id) {
        byte[] key = (server + "\n" + source.deviceId() + "\n" + source.channelId()).getBytes(StandardCharsets.UTF_8);
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(key);
            return "plan_" + HexFormat.of().formatHex(digest, 0, 16) + "_" + id;
        } catch (java.security.NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private MediaNodeDTO node(String server) {
        var node = nodes.getDTOByServerId(server);
        if (node == null || node.getId() == null || !Boolean.TRUE.equals(node.getEnabled())
            || !server.equals(node.getServerId())) throw new IllegalStateException("计划节点不可用");
        return node;
    }

    private MediaNodeDTO resolve(Run run, Source source) {
        var node = node(run.node());
        if (!node.getId().equals(run.nodePk()) || !run.id().matches("[0-9a-f]{32}")
            || !stream(run.node(), source, run.id()).equals(run.stream())) {
            throw new IllegalStateException("录像代次归属不符");
        }
        return node;
    }

    void ensureFree(Run run, Source source) {
        if (run.proxyOwned() || lookup(resolve(run, source), run) != null) throw new IllegalStateException("录像代理冲突");
    }

    boolean recording(Run run, Source source) {
        if (!run.proxyOwned()) return false;
        var row = lookup(resolve(run, source), run);
        return row != null && Boolean.TRUE.equals(row.getBoolean("isRecordingMP4"));
    }

    void start(Run run, Source source, String url) {
        if (!run.proxyOwned() || url == null || !url.startsWith("rtsp://")) throw new IllegalStateException("计划来源不可用");
        var node = resolve(run, source);
        call(node, "addStreamProxy", Map.of("vhost", VHOST, "app", APP, "stream", run.stream(), "url", url,
            "retry_count", 0, "timeout_sec", 5, "auto_close", 0, "enable_rtsp", 1, "enable_mp4", 1, "enable_hls", 0));
        if (!recording(run, source)) throw new IllegalStateException("计划录像未确认");
    }

    void stop(Run run, Source source) {
        if (!run.proxyOwned()) return;
        var node = resolve(run, source);
        var row = lookup(node, run);
        if (row != null && Boolean.TRUE.equals(row.getBoolean("isRecordingMP4"))) {
            call(node, "stopRecord", Map.of("vhost", VHOST, "app", APP, "stream", run.stream(), "type", 1));
        }
        // A transport timeout on add may leave a proxy without RTSP. Always remove that unique key as well.
        call(node, "delStreamProxy", Map.of("key", VHOST + "/" + APP + "/" + run.stream()));
        if (lookup(node, run) != null) throw new IllegalStateException("计划释放未确认");
    }

    private JSONObject lookup(MediaNodeDTO node, Run run) {
        var response = call(node, "getMediaList",
            Map.of("vhost", VHOST, "app", APP, "schema", "rtsp", "stream", run.stream()));
        var rows = response.getJSONArray("data");
        if (rows == null) {
            // Some nodes omit data for an empty list. Require an explicit negative response before taking ownership.
            var probe = call(node, "isMediaOnline",
                Map.of("vhost", VHOST, "app", APP, "schema", "rtsp", "stream", run.stream()));
            if (!Boolean.FALSE.equals(probe.get("online"))) throw new IllegalStateException("无法确认代理是否存在");
            return null;
        }
        if (rows.isEmpty()) return null;
        var row = rows.getJSONObject(0);
        if (rows.size() != 1 || !VHOST.equals(row.getString("vhost")) || !APP.equals(row.getString("app"))
            || !"rtsp".equals(row.getString("schema")) || !run.stream().equals(row.getString("stream"))
            || row.getBoolean("isRecordingMP4") == null) {
            throw new IllegalStateException("计划代理响应不匹配");
        }
        return row;
    }

    private JSONObject call(MediaNodeDTO node, String operation, Map<String, ?> params) {
        try {
            var response = JSON.parseObject(ZlmRestService.doApiJson(node.getHost(), node.getSecret(),
                "/index/api/" + operation, JSON.toJSONString(params)));
            if (response != null && Integer.valueOf(0).equals(response.getInteger("code"))) return response;
        } catch (RuntimeException ignored) {
            // The transport exception can contain an authenticated source URL.
        }
        throw new IllegalStateException("计划媒体节点操作未确认");
    }
}
