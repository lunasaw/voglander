package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.zlm.api.ZlmRestService;
import java.util.Map;

/** ZLM RTP egress, using the JSON API to send every RTP parameter, independent of source protocol. */
final class CascadeRtpRelay {
    private CascadeRtpRelay() {}

    static int start(CascadeLiveSource.Stream stream, String peer, int port, String ssrc) {
        var result = call(stream, "startSendRtp", Map.of(
            "vhost", stream.vhost(), "app", stream.app(), "stream", stream.stream(),
            "ssrc", ssrc, "dst_url", peer, "dst_port", port, "is_udp", 1, "use_ps", 1, "pt", 96));
        Integer local = result.getInteger("local_port");
        if (local == null || local < 1 || local > 65535) throw new IllegalStateException("Invalid RTP source port");
        return local;
    }

    static void stop(CascadeLiveSource.Stream stream, String ssrc) {
        call(stream, "stopSendRtp", Map.of(
            "vhost", stream.vhost(), "app", stream.app(), "stream", stream.stream(), "ssrc", ssrc));
    }

    private static JSONObject call(CascadeLiveSource.Stream stream, String op, Map<String, ?> args) {
        try {
            var result = JSON.parseObject(ZlmRestService.doApiJson(stream.host(), stream.secret(), "/index/api/" + op,
                JSON.toJSONString(args)));
            if (result != null && Integer.valueOf(0).equals(result.getInteger("code"))) return result;
        } catch (RuntimeException ignored) {
            // The transport exception can contain credentials. Do not propagate it.
        }
        throw new IllegalStateException("Media node did not complete " + op);
    }
}
