package io.github.lunasaw.voglander.intergration.wrapper.gb28181.talk;

import static org.junit.jupiter.api.Assertions.*;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.web.server.ResponseStatusException;
import org.junit.jupiter.api.Test;

class GbTalkSignalingTest {
    private static final String DEVICE = "34020000001320000011";
    private static final String FIRST = "34020000001320000012";
    private static final String SECOND = "34020000001320000013";
    private static final String OWNER = "owner";

    @Test
    void slowInviteDoesNotDelayOtherChannelFrames() throws Exception {
        framesWhileSignalingIsBlocked(BlockingSignal.INVITE);
    }

    @Test
    void slowByeDoesNotDelayOtherChannelFrames() throws Exception {
        framesWhileSignalingIsBlocked(BlockingSignal.STOP_BYE);
    }

    @Test
    void slowTimeoutByeDoesNotDelayOtherChannelFrames() throws Exception {
        framesWhileSignalingIsBlocked(BlockingSignal.TIMEOUT_BYE);
    }

    private enum BlockingSignal { INVITE, STOP_BYE, TIMEOUT_BYE }

    private void framesWhileSignalingIsBlocked(BlockingSignal blocked) throws Exception {
        Inet4Address loop = (Inet4Address) InetAddress.getByName("127.0.0.1");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var ports = new ConcurrentHashMap<String, Integer>();
        var byes = new ConcurrentLinkedQueue<String>();
        var commands = new GbTalkService.Signaling() {
            public String invite(String device, String channel, String ip, int port, String ssrc, boolean duplex) {
                ports.put(channel, port);
                if (channel.equals(SECOND) && blocked == BlockingSignal.INVITE) waitAtGate(entered, release);
                return channel;
            }

            public void bye(String id) {
                if (id.equals(SECOND) && blocked != BlockingSignal.INVITE) waitAtGate(entered, release);
                byes.add(id);
            }
        };
        var workers = Executors.newSingleThreadExecutor();
        var service = new GbTalkService(commands, (device, channel) -> loop, DEVICE + "/" + FIRST + "," + DEVICE + "/" + SECOND,
            "127.0.0.1", "127.0.0.1");
        try (var receiver = new DatagramSocket(0, loop)) {
            if (blocked == BlockingSignal.TIMEOUT_BYE) {
                var expired = service.start(DEVICE, SECOND, OWNER, false);
                service.beginTicks();
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                var missing = assertThrows(ResponseStatusException.class, () -> service.status(expired.id(), OWNER));
                assertEquals(404, missing.getStatusCode().value());
                reusable(loop, ports.get(SECOND));
                var first = ready(service, receiver);
                service.audio(first.id(), OWNER, new byte[1600]);
                assertFrames(receiver, ports.get(FIRST));
                assertTrue(byes.isEmpty());
                release.countDown();
                service.shutdown();
                assertEquals(2, byes.size());
                assertTrue(byes.contains(SECOND));
                assertTrue(byes.contains(FIRST));
                return;
            }

            var first = ready(service, receiver);
            var second = blocked == BlockingSignal.INVITE ? null : service.start(DEVICE, SECOND, OWNER, false);
            service.audio(first.id(), OWNER, new byte[1600]);
            var slow = workers.submit(() -> {
                if (blocked == BlockingSignal.INVITE) return service.start(DEVICE, SECOND, OWNER, false);
                service.stop(second.id(), OWNER);
                return second;
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            service.beginTicks();
            assertFrames(receiver, ports.get(FIRST));
            assertFalse(slow.isDone());
            release.countDown();
            var completed = slow.get(5, TimeUnit.SECONDS);
            if (blocked == BlockingSignal.INVITE) service.stop(completed.id(), OWNER);
            assertEquals("ready", service.status(first.id(), OWNER).state());
            assertEquals(SECOND, byes.poll());
            assertTrue(byes.isEmpty());
            reusable(loop, ports.get(SECOND));
        } finally {
            release.countDown();
            workers.shutdown();
            try {
                assertTrue(workers.awaitTermination(6, TimeUnit.SECONDS));
            } finally {
                service.shutdown();
            }
        }
    }

    private GbTalkService.State ready(GbTalkService service, DatagramSocket receiver) {
        var first = service.start(DEVICE, FIRST, OWNER, false);
        assertTrue(service.inviteOk(FIRST, FIRST, "v=0\r\nc=IN IP4 127.0.0.1\r\nm=audio "
            + receiver.getLocalPort() + " RTP/AVP 8\r\na=recvonly\r\n"));
        return first;
    }

    private static void reusable(Inet4Address loop, int port) throws Exception {
        try (var rebound = new DatagramSocket(new InetSocketAddress(loop, port))) {
            assertEquals(port, rebound.getLocalPort());
        }
    }

    private void assertFrames(DatagramSocket receiver, int port) throws Exception {
        receiver.setSoTimeout(1000);
        int previousSequence = -1;
        int previousTimestamp = 0;
        for (int i = 0; i < 5; i++) {
            var packet = new DatagramPacket(new byte[172], 172);
            receiver.receive(packet);
            assertEquals(172, packet.getLength());
            assertEquals(port, packet.getPort());
            var header = ByteBuffer.wrap(packet.getData());
            int sequence = Short.toUnsignedInt(header.getShort(2));
            int timestamp = header.getInt(4);
            if (i > 0) {
                assertEquals((previousSequence + 1) & 0xffff, sequence);
                assertEquals(previousTimestamp + 160, timestamp);
            }
            previousSequence = sequence;
            previousTimestamp = timestamp;
        }
    }

    @Test
    void offlineDuringInviteRetiresOnlyThatCallAndCoalescesLateAnswers() throws Exception {
        Inet4Address loop = (Inet4Address) InetAddress.getByName("127.0.0.1");
        var inviting = new CountDownLatch(1);
        var releaseInvite = new CountDownLatch(1);
        var closing = new CountDownLatch(1);
        var releaseBye = new CountDownLatch(1);
        var port = new AtomicInteger();
        var invites = new AtomicInteger();
        var byes = new AtomicInteger();
        var commands = new GbTalkService.Signaling() {
            public String invite(String device, String channel, String ip, int udpPort, String ssrc, boolean duplex) {
                if (invites.incrementAndGet() == 1) {
                    port.set(udpPort);
                    waitAtGate(inviting, releaseInvite);
                    return "old-call";
                }
                assertEquals(2, byes.get());
                return "new-call";
            }

            public void bye(String id) {
                if (id.equals("old-call") && byes.incrementAndGet() == 1) waitAtGate(closing, releaseBye);
            }
        };
        var service = new GbTalkService(commands, (device, channel) -> loop, DEVICE + "/" + SECOND, "127.0.0.1", "127.0.0.1");
        var workers = Executors.newFixedThreadPool(2);
        try {
            var starting = workers.submit(() -> service.start(DEVICE, SECOND, OWNER, false));
            assertTrue(inviting.await(5, TimeUnit.SECONDS));
            service.deviceOffline(DEVICE);
            reusable(loop, port.get());
            releaseInvite.countDown();
            assertTrue(closing.await(5, TimeUnit.SECONDS));
            assertTrue(service.inviteOk("old-call", SECOND, ""));
            assertTrue(service.inviteOk("old-call", SECOND, ""));
            assertEquals(1, byes.get());

            var restartAttempted = new CountDownLatch(1);
            var replacement = workers.submit(() -> {
                restartAttempted.countDown();
                return service.start(DEVICE, SECOND, OWNER, false);
            });
            assertTrue(restartAttempted.await(5, TimeUnit.SECONDS));
            assertEquals(1, invites.get());
            releaseBye.countDown();
            var old = starting.get(5, TimeUnit.SECONDS);
            var current = replacement.get(5, TimeUnit.SECONDS);
            assertNotEquals(old.id(), current.id());
            assertEquals("negotiating", service.status(current.id(), OWNER).state());
            var stale = assertThrows(ResponseStatusException.class, () -> service.status(old.id(), OWNER));
            assertEquals(404, stale.getStatusCode().value());
            assertEquals(2, byes.get());
        } finally {
            releaseInvite.countDown();
            releaseBye.countDown();
            workers.shutdown();
            try {
                assertTrue(workers.awaitTermination(6, TimeUnit.SECONDS));
            } finally {
                service.shutdown();
            }
        }
    }

    @Test
    void earlyAnswerWaitsForItsCallIdAndKeepsDuplicateIdempotent() throws Exception {
        Inet4Address loop = (Inet4Address) InetAddress.getByName("127.0.0.1");
        var inviting = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var byes = new ConcurrentLinkedQueue<String>();
        var commands = new GbTalkService.Signaling() {
            public String invite(String device, String channel, String ip, int port, String ssrc, boolean duplex) {
                waitAtGate(inviting, release);
                return "early-call";
            }

            public void bye(String id) { byes.add(id); }
        };
        var service = new GbTalkService(commands, (device, channel) -> loop, DEVICE + "/" + FIRST, "127.0.0.1", "127.0.0.1");
        var workers = Executors.newFixedThreadPool(2);
        try (var receiver = new DatagramSocket(0, loop)) {
            var state = workers.submit(() -> service.start(DEVICE, FIRST, OWNER, false));
            assertTrue(inviting.await(5, TimeUnit.SECONDS));
            var entered = new CountDownLatch(1);
            var callback = workers.submit(() -> {
                entered.countDown();
                return service.inviteOk("early-call", FIRST, "v=0\r\nc=IN IP4 127.0.0.1\r\nm=audio "
                    + receiver.getLocalPort() + " RTP/AVP 8\r\na=recvonly\r\n");
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> callback.get(100, TimeUnit.MILLISECONDS));
            release.countDown();
            assertTrue(callback.get(5, TimeUnit.SECONDS));

            var active = state.get(5, TimeUnit.SECONDS);
            assertTrue(service.inviteOk("early-call", FIRST, "duplicate-invalid-sdp"));
            assertEquals("ready", service.status(active.id(), OWNER).state());
            assertTrue(byes.isEmpty());
            assertFalse(service.ended("unrelated-call", FIRST));
            service.shutdown();
            assertEquals("early-call", byes.poll());
        } finally {
            release.countDown();
            workers.shutdown();
            try {
                assertTrue(workers.awaitTermination(6, TimeUnit.SECONDS));
            } finally {
                service.shutdown();
            }
        }
    }

    @Test
    void shutdownDrainsAnInFlightInviteAndReclaimsItsPort() throws Exception {
        Inet4Address loop = (Inet4Address) InetAddress.getByName("127.0.0.1");
        var inviting = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var firstBye = new CountDownLatch(1);
        var ports = new ConcurrentHashMap<String, Integer>();
        var byes = new ConcurrentLinkedQueue<String>();
        var commands = new GbTalkService.Signaling() {
            public String invite(String device, String channel, String ip, int port, String ssrc, boolean duplex) {
                ports.put(channel, port);
                if (channel.equals(SECOND)) waitAtGate(inviting, release);
                return channel;
            }

            public void bye(String id) {
                byes.add(id);
                if (id.equals(FIRST)) {
                    firstBye.countDown();
                    throw new IllegalStateException("test BYE refusal");
                }
            }
        };
        var service = new GbTalkService(commands, (device, channel) -> loop, DEVICE + "/" + FIRST + "," + DEVICE + "/" + SECOND,
            "127.0.0.1", "127.0.0.1");
        var workers = Executors.newFixedThreadPool(2);
        try (var receiver = new DatagramSocket(0, loop)) {
            var first = ready(service, receiver);
            var second = workers.submit(() -> service.start(DEVICE, SECOND, OWNER, false));
            assertTrue(inviting.await(5, TimeUnit.SECONDS));
            var stopping = workers.submit(service::shutdown);
            assertTrue(firstBye.await(2, TimeUnit.SECONDS));
            assertFalse(stopping.isDone());
            reusable(loop, ports.get(FIRST));
            reusable(loop, ports.get(SECOND));

            release.countDown();
            var cancelled = second.get(5, TimeUnit.SECONDS);
            stopping.get(5, TimeUnit.SECONDS);
            var firstClosed = assertThrows(ResponseStatusException.class, () -> service.status(first.id(), OWNER));
            var secondClosed = assertThrows(ResponseStatusException.class, () -> service.status(cancelled.id(), OWNER));
            assertEquals(404, firstClosed.getStatusCode().value());
            assertEquals(404, secondClosed.getStatusCode().value());
            assertEquals(FIRST, byes.poll());
            assertEquals(SECOND, byes.poll());
            assertTrue(byes.isEmpty());
        } finally {
            release.countDown();
            workers.shutdown();
            try {
                assertTrue(workers.awaitTermination(6, TimeUnit.SECONDS));
            } finally {
                service.shutdown();
            }
        }
    }

    @Test
    void fullSeatCheckWaitsForTheClosingSeatThenAdmitsTheNewChannel() throws Exception {
        Inet4Address loop = (Inet4Address) InetAddress.getByName("127.0.0.1");
        var closing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var invites = new AtomicInteger();
        var commands = new GbTalkService.Signaling() {
            public String invite(String device, String channel, String ip, int port, String ssrc, boolean duplex) {
                invites.incrementAndGet();
                return channel;
            }

            public void bye(String id) {
                if (id.equals(FIRST)) waitAtGate(closing, release);
            }
        };
        var channels = IntStream.range(0, 13).mapToObj(i -> DEVICE + "/" + channel(i)).collect(Collectors.joining(","));
        var service = new GbTalkService(commands, (device, channel) -> loop, channels, "127.0.0.1", "127.0.0.1");
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = service.start(DEVICE, FIRST, OWNER, false);
            for (int i = 1; i < 12; i++) service.start(DEVICE, channel(i), OWNER, false);
            var stop = workers.submit(() -> service.stop(first.id(), OWNER));
            assertTrue(closing.await(5, TimeUnit.SECONDS));

            var attempted = new CountDownLatch(1);
            var starting = workers.submit(() -> {
                attempted.countDown();
                return service.start(DEVICE, channel(12), OWNER, false);
            });
            assertTrue(attempted.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> starting.get(100, TimeUnit.MILLISECONDS));
            assertEquals(12, invites.get());
            release.countDown();
            stop.get(5, TimeUnit.SECONDS);
            var replacement = starting.get(5, TimeUnit.SECONDS);
            assertEquals(13, invites.get());
            assertEquals("negotiating", service.status(replacement.id(), OWNER).state());
        } finally {
            release.countDown();
            workers.shutdown();
            try {
                assertTrue(workers.awaitTermination(6, TimeUnit.SECONDS));
            } finally {
                service.shutdown();
            }
        }
    }

    private static String channel(int index) {
        return "340200000013200000" + (12 + index);
    }

    private static void waitAtGate(CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        try {
            assertTrue(release.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
