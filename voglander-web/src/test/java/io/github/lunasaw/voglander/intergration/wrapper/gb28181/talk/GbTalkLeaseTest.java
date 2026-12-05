package io.github.lunasaw.voglander.intergration.wrapper.gb28181.talk;

import java.net.*;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;

class GbTalkLeaseTest {
    static final String DEVICE = "34020000001320000011", CHANNEL = "34020000001320000012";

    @Test
    void remoteAudioNegotiationNeedsCorrectDestinationAndOwner() throws Exception {
        String call = UUID.randomUUID().toString();
        var sentBye = new AtomicReference<String>();
        var commands = new GbTalkService.Signaling() {
            @Override public String invite(String device, String channel, String ip, int port, String ssrc) {
                assertEquals(DEVICE, device);
                assertEquals(CHANNEL, channel);
                assertEquals("127.0.0.1", ip);
                assertTrue(port > 0 && ssrc.matches("[0-9]+"));
                return call;
            }
            @Override public void bye(String id) { sentBye.set(id); }
        };
        var addr = (Inet4Address) InetAddress.getByName("127.0.0.1");
        var talk = new GbTalkService(commands, (device, channel) -> addr, DEVICE + "/" + CHANNEL, "127.0.0.1", "127.0.0.1");
        var view = talk.start(DEVICE, CHANNEL, "owner");
        assertEquals("negotiating", view.state());
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
            () -> talk.start(DEVICE, CHANNEL, "other")).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
            () -> talk.audio(view.id(), "other", new byte[320])).getStatusCode());
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
            () -> talk.audio(view.id(), "owner", new byte[320])).getStatusCode());

        try (var receiver = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            assertTrue(talk.inviteOk(call, CHANNEL, "v=0\r\nc=IN IP4 127.0.0.1\r\nm=audio "
                + receiver.getLocalPort() + " RTP/AVP 8\r\na=recvonly\r\n"));
            assertEquals("ready", talk.status(view.id(), "owner").state());
            talk.audio(view.id(), "owner", new byte[1600]);
            assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> talk.audio(view.id(), "owner", new byte[1601])).getStatusCode());
            talk.stop(view.id(), "owner");
            assertEquals(call, sentBye.get());
            assertThrows(ResponseStatusException.class, () -> talk.status(view.id(), "owner"));
            assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
                receiver.setSoTimeout(200);
                assertThrows(SocketTimeoutException.class, () -> receiver.receive(new DatagramPacket(new byte[512], 512)));
            });
        }
    }
}
