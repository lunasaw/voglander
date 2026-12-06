package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.lunasaw.gb28181.common.entity.notify.DeviceKeepLiveNotify;
import io.github.lunasaw.gb28181.common.transmit.cmd.CommandContext;
import io.github.lunasaw.gbproxy.client.transmit.cmd.ClientCommandSender;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;

import org.junit.jupiter.api.Test;

class CascadeKeepaliveSenderTest {
    @Test
    void remoteAckEvenBeforeSendReturnsCompletesHeartbeat() {
        var sender = mock(ClientCommandSender.class);
        when(sender.send(any())).thenAnswer(invocation -> {
            CommandContext context = invocation.getArgument(0);
            assertEquals("MESSAGE", context.getCommandType());
            assertEquals("OK", ((DeviceKeepLiveNotify) context.getBody()).getStatus());
            context.getOkEvent().response(null);
            return "fast-ack";
        });
        assertTrue(new CascadeKeepaliveSender(sender).send(new FromDevice(), new ToDevice()).join());
    }

    @Test
    void remoteErrorCompletesHeartbeatAsFailure() {
        var sender = mock(ClientCommandSender.class);
        when(sender.send(any())).thenAnswer(invocation -> {
            CommandContext context = invocation.getArgument(0);
            context.getErrorEvent().response(null);
            return "remote-error";
        });
        assertFalse(new CascadeKeepaliveSender(sender).send(new FromDevice(), new ToDevice()).join());
    }
}
