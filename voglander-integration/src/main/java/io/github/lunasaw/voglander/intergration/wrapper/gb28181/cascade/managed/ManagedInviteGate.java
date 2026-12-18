package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.managed;

import java.time.Instant;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.Invite;

public interface ManagedInviteGate {
    record Relay(String address, int port) {}
    boolean receives(String platform, String channel);
    Relay receive(Invite actual, CascadeChannelDTO channel, Instant from, Instant to);
}
