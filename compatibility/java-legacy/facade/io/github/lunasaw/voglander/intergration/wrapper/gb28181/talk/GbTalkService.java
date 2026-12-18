package io.github.lunasaw.voglander.intergration.wrapper.gb28181.talk;

import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.media.VoglanderServerMediaCommand;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.LegacyTalk;

public class GbTalkService extends LegacyTalk {
    public GbTalkService(VoglanderServerMediaCommand commands, DeviceManager devices, DeviceChannelManager channels,
            String allowed, String advertisedIp, String bindIp) {
        super(commands, devices, channels, allowed, advertisedIp, bindIp);
    }
}
