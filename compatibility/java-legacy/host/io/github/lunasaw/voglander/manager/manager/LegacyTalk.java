package io.github.lunasaw.voglander.manager.manager;

import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.media.VoglanderServerMediaCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.talk.GbTalkService;

/** The old constructor mentions both legacy manager types. Resolve them on the host side. */
public abstract class LegacyTalk {
    private final GbTalkService target;

    protected LegacyTalk(VoglanderServerMediaCommand commands, LegacyDeviceManager devices,
            LegacyDeviceChannelManager channels, String allowed, String advertisedIp, String bindIp) {
        target = new GbTalkService(commands, devices == null ? null : devices.target, channels == null ? null : channels.target,
            allowed, advertisedIp, bindIp);
    }

    public boolean enabled(String device, String channel) {
        return target.enabled(device, channel);
    }

    public GbTalkService.State start(String device, String channel, String owner, boolean duplex) {
        return target.start(device, channel, owner, duplex);
    }

    public GbTalkService.State status(String id, String owner) {
        return target.status(id, owner);
    }

    public void audio(String id, String owner, byte[] pcm) {
        target.audio(id, owner, pcm);
    }

    public byte[] downlink(String id, String owner) {
        return target.downlink(id, owner);
    }

    public void stop(String id, String owner) {
        target.stop(id, owner);
    }

    public boolean inviteOk(String callId, String device, String answer) {
        return target.inviteOk(callId, device, answer);
    }

    public boolean ended(String call, String device) {
        return target.ended(call, device);
    }

    public void deviceOffline(String device) {
        target.deviceOffline(device);
    }
}
