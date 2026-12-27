package io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.UUID;

import javax.sip.Dialog;
import javax.sip.DialogState;
import javax.sip.address.Address;
import javax.sip.address.SipURI;

import org.junit.jupiter.api.Test;

import io.github.lunasaw.sip.common.transmit.DialogRegistry;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.subscribe.VoglanderServerSubscribeCommand;

class SubscriptionDialogTest {
    @Test
    void retirementOnlyTargetsThisDevicesLiveConfirmedSubscription() {
        var commands = new VoglanderServerSubscribeCommand();
        String call = UUID.randomUUID().toString();
        var dialog = mock(Dialog.class);
        var peer = mock(Address.class);
        var uri = mock(SipURI.class);
        when(dialog.getRemoteParty()).thenReturn(peer);
        when(peer.getURI()).thenReturn(uri);
        when(uri.getUser()).thenReturn("camera");
        when(dialog.getState()).thenReturn(DialogState.CONFIRMED);
        try {
            assertFalse(commands.ownsSubscription("camera", call));
            DialogRegistry.register(call, dialog);
            assertFalse(commands.ownsSubscription("camera", call));
            DialogRegistry.register(call, dialog, System.currentTimeMillis() - 1, DialogRegistry.KIND_SUBSCRIBE);
            assertFalse(commands.ownsSubscription("camera", call));
            DialogRegistry.register(call, dialog, System.currentTimeMillis() + 30_000, DialogRegistry.KIND_SUBSCRIBE);
            assertFalse(commands.ownsSubscription("other", call));
            assertTrue(commands.ownsSubscription("camera", call));
            when(dialog.getState()).thenReturn(DialogState.TERMINATED);
            assertFalse(commands.ownsSubscription("camera", call));
        } finally {
            DialogRegistry.remove(call, dialog);
        }
    }
}
