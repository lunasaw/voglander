package io.github.lunasaw.voglander.manager.domaon.media;

import java.util.List;

import com.alibaba.fastjson2.JSON;

/** Recovery receipts carried by the affected media session, independent of Redis availability. */
public record MediaEstablishmentRecovery(String previousExtend, List<Attempt> attempts) {
    public static final String PREFIX = "{\"liveEstablishmentRecovery\":";

    public enum Step { PENDING, SENT, CONFIRMED }

    public record Attempt(String token, boolean first, boolean rollbackPending, String callId, boolean reserved,
                          Integer rtpPort, Step rtp, Step sip) {
        public Attempt rolledBack() {
            return new Attempt(token, first, false, callId, reserved, rtpPort, rtp, sip);
        }

        public Attempt withRtp(Step step) {
            return new Attempt(token, first, rollbackPending, callId, reserved, rtpPort, step, sip);
        }

        public Attempt withSip(Step step) {
            return new Attempt(token, first, rollbackPending, callId, reserved, rtpPort, rtp, step);
        }
    }

    public static boolean pending(String extend) {
        return extend != null && extend.startsWith(PREFIX);
    }

    public static MediaEstablishmentRecovery read(String extend) {
        if (!pending(extend)) return new MediaEstablishmentRecovery(extend, List.of());
        var value = JSON.parseObject(extend).getJSONObject("liveEstablishmentRecovery");
        return new MediaEstablishmentRecovery(value.getString("previousExtend"),
            value.getJSONArray("attempts").toJavaList(Attempt.class));
    }

    public String encode() {
        return attempts.isEmpty() ? previousExtend : PREFIX + JSON.toJSONString(this) + "}";
    }
}
