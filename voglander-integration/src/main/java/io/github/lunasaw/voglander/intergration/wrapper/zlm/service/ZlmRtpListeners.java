package io.github.lunasaw.voglander.intergration.wrapper.zlm.service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.zlm.api.ZlmRestService;

/** SDK 1.0.12 drops stream_id when binding RtpServer. Keep its transport and validate the wire fields here. */
@Component
public class ZlmRtpListeners {
    /** A missing listener and an unreadable listing must never have the same result. */
    public Map<String, Integer> read(String host, String secret) {
        String body = ZlmRestService.doApi(host, secret, "/index/api/listRtpServer", new HashMap<>());
        JSONObject response = JSON.parseObject(body);
        if (response == null || !Integer.valueOf(0).equals(response.get("code"))) {
            throw new IllegalStateException("ZLM 未能返回 RTP 监听列表");
        }
        // ZLM omits data when no listener exists. Explicit null or a malformed row is inconclusive.
        if (!response.containsKey("data")) return Map.of();
        if (!(response.get("data") instanceof List<?> rows)) throw invalidListing();
        Map<String, Integer> ports = new HashMap<>();
        for (Object item : rows) {
            if (!(item instanceof JSONObject row)) throw invalidListing();
            Object stream = row.containsKey("stream_id") ? row.get("stream_id") : row.get("streamId");
            if (!(stream instanceof String id) || id.isBlank()
                || (row.containsKey("streamId") && !id.equals(row.get("streamId")))) throw invalidListing();
            Object port = row.get("port");
            if (!(port instanceof Integer || port instanceof String) || !port.toString().matches("[0-9]{1,5}")) {
                throw invalidListing();
            }
            int number = Integer.parseInt(port.toString());
            if (number < 1 || number > 65535 || ports.putIfAbsent(id, number) != null) throw invalidListing();
        }
        return Map.copyOf(ports);
    }

    private static IllegalStateException invalidListing() {
        return new IllegalStateException("ZLM RTP 监听记录缺失、重复或格式无效");
    }
}
