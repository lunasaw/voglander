package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.zlm.api.ZlmRestService;
import java.util.Map;

/** ZLM RTP egress, using the JSON API to send every RTP parameter, independent of source protocol. */
final class CascadeRtpRelay {
    private CascadeRtpRelay() {}

    static int start(CascadeLiveSource.Stream stream, String peer, int port, String ssrc) {
        return start(stream, peer, port, ssrc, null);
    }

    static int start(CascadeLiveSource.Stream stream, String peer, int port, String ssrc, String offeredSetup) {
        // setup 描述的是上级收流端的角色。被动收流时由本端主动连接上级给出的端口。
        boolean listen = "active".equalsIgnoreCase(offeredSetup);
        if (offeredSetup != null && !listen && !"passive".equalsIgnoreCase(offeredSetup)) {
            throw new IllegalArgumentException("Invalid RTP setup");
        }
        var args = new java.util.LinkedHashMap<String, Object>();
        args.put("vhost", stream.vhost());
        args.put("app", stream.app());
        args.put("stream", stream.stream());
        args.put("ssrc", ssrc);
        args.put("use_ps", 1);
        args.put("pt", 96);
        if (!listen) {
            args.put("dst_url", peer);
            args.put("dst_port", port);
            args.put("is_udp", offeredSetup == null ? 1 : 0);
        }
        var result = call(stream, listen ? "startSendRtpPassive" : "startSendRtp", args);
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
