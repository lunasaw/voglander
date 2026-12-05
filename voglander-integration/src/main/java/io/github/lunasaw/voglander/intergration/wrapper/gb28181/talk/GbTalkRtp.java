package io.github.lunasaw.voglander.intergration.wrapper.gb28181.talk;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.security.SecureRandom;
import java.util.regex.Pattern;

/** GB28181 Talk media: one negotiated UDP destination, G.711 A-law, 20 ms RTP frames. */
public final class GbTalkRtp {
    public static final int SAMPLES = 160;
    public static final int PCM_BYTES = 2 * SAMPLES;
    private static final Pattern SPACE = Pattern.compile("\\s+");
    private static final SecureRandom RANDOM = new SecureRandom();

    @FunctionalInterface private interface UdpSend { void send(ByteBuffer packet) throws IOException; }
    private final UdpSend transport;
    private final int ssrc;
    private int sequence = RANDOM.nextInt(1 << 16);
    private int timestamp = RANDOM.nextInt();
    private boolean first = true;

    public GbTalkRtp(DatagramSocket socket, InetSocketAddress destination, int ssrc) {
        this(packet -> socket.send(new DatagramPacket(packet.array(), packet.remaining(), destination)), ssrc);
    }

    public GbTalkRtp(DatagramChannel channel, InetSocketAddress destination, int ssrc) {
        this(packet -> channel.send(packet, destination), ssrc);
    }

    private GbTalkRtp(UdpSend transport, int ssrc) {
        this.transport = transport;
        this.ssrc = ssrc;
    }

    /**
     * The SDP may supply only a port on the already authorized registered device IP. Do not resolve advertised
     * host names, or send audio to an unsolicited third-party SDP address.
     */
    public static InetSocketAddress answer(String sdp, Inet4Address registeredAddress) {
        return answer(sdp, registeredAddress, false);
    }

    public static InetSocketAddress answer(String sdp, Inet4Address registeredAddress, boolean duplex) {
        if (sdp == null || sdp.length() > 8192) throw rejected();
        String sessionHost = null;
        String audioHost = null;
        String sessionDirection = null;
        String audioDirection = null;
        boolean mediaStarted = false;
        boolean audio = false;
        boolean seenAudio = false;
        int port = 0;
        for (String raw : sdp.split("\\R")) {
            String line = raw.strip();
            if (line.startsWith("m=")) {
                mediaStarted = true;
                audio = line.startsWith("m=audio ");
                if (!audio) continue;
                if (seenAudio) throw rejected();
                seenAudio = true;
                var media = SPACE.split(line.substring(2));
                if (media.length < 4 || !"RTP/AVP".equals(media[2]) || !media[1].matches("[0-9]{1,5}")) throw rejected();
                port = Integer.parseInt(media[1]);
                boolean pcma = false;
                for (int i = 3; i < media.length; i++) if ("8".equals(media[i])) pcma = true;
                if (!pcma || port == 0 || port > 65535) throw rejected();
            } else if (line.startsWith("c=") && (audio || !mediaStarted)) {
                var address = SPACE.split(line.substring(2));
                if (address.length != 3 || !"IN".equals(address[0]) || !"IP4".equals(address[1])) throw rejected();
                if (audio) {
                    if (audioHost != null) throw rejected();
                    audioHost = address[2];
                } else {
                    if (sessionHost != null) throw rejected();
                    sessionHost = address[2];
                }
            } else if (line.matches("a=(sendrecv|sendonly|recvonly|inactive)")) {
                if (audio) {
                    if (audioDirection != null) throw rejected();
                    audioDirection = line.substring(2);
                } else if (!mediaStarted) {
                    if (sessionDirection != null) throw rejected();
                    sessionDirection = line.substring(2);
                }
            } else if (audio && line.startsWith("a=rtpmap:8 ")
                && !"a=rtpmap:8 PCMA/8000".equalsIgnoreCase(line)
                && !"a=rtpmap:8 PCMA/8000/1".equalsIgnoreCase(line)) {
                throw rejected();
            }
        }
        String ip = audioHost == null ? sessionHost : audioHost;
        String direction = audioDirection == null ? sessionDirection : audioDirection;
        if (!seenAudio || !registeredAddress.getHostAddress().equals(ip)
            || ("sendonly".equals(direction) || "inactive".equals(direction))
            || (duplex && "recvonly".equals(direction))) throw rejected();
        return new InetSocketAddress(registeredAddress, port);
    }

    public synchronized void send(byte[] pcm, int offset) throws IOException {
        if (offset < 0 || offset > pcm.length - PCM_BYTES) throw new IllegalArgumentException("Incomplete PCM frame");
        var packet = ByteBuffer.allocate(12 + SAMPLES);
        packet.put((byte) 0x80).put((byte) (8 | (first ? 0x80 : 0)));
        packet.putShort((short) sequence++).putInt(timestamp).putInt(ssrc);
        timestamp += SAMPLES;
        first = false;
        for (int i = offset; i < offset + PCM_BYTES; i += 2) {
            short sample = (short) ((pcm[i] & 255) | (pcm[i + 1] << 8));
            packet.put(encode(sample));
        }
        transport.send(packet.flip());
    }

    static byte encode(short input) {
        int magnitude = input >> 3;
        int mask = magnitude < 0 ? 0x55 : 0xd5;
        if (magnitude < 0) magnitude = -magnitude - 1;
        int segment = 0;
        while (segment < 8 && magnitude > ((32 << segment) - 1)) segment++;
        if (segment == 8) return (byte) (0x7f ^ mask);
        int quantized = (magnitude >> (segment < 2 ? 1 : segment)) & 15;
        return (byte) (((segment << 4) | quantized) ^ mask);
    }


    /** Connected media partner only; strict RTP/AVP PCMA with independent peer SSRC. */
    public static final class Receiver {
        private final InetSocketAddress expected;
        private final ByteBuffer datagram = ByteBuffer.allocate(1500);
        private Integer source;
        private int sequence;

        public Receiver(InetSocketAddress expected) { this.expected = expected; }

        public byte[] receive(DatagramChannel channel) throws IOException {
            datagram.clear();
            var address = channel.receive(datagram);
            if (address == null) return null;
            int size = datagram.position();
            datagram.flip();
            if (!expected.equals(address) || size < 13) return new byte[0];
            int flags = datagram.get() & 255, type = datagram.get() & 127;
            if (flags >>> 6 != 2 || type != 8) return new byte[0];
            int incomingSeq = Short.toUnsignedInt(datagram.getShort());
            datagram.getInt();
            int ssrc = datagram.getInt();
            int delta = (incomingSeq - sequence) & 0xffff;
            if (source != null && (source != ssrc || delta == 0 || delta > 0x7fff)) return new byte[0];
            int start = 12 + (flags & 15) * 4;
            if ((flags & 16) != 0) {
                if (start + 4 > size) return new byte[0];
                start += 4 + 4 * Short.toUnsignedInt(datagram.getShort(start + 2));
            }
            int padding = (flags & 32) != 0 ? Byte.toUnsignedInt(datagram.get(size - 1)) : 0;
            if ((flags & 32) != 0 && padding == 0) return new byte[0];
            int count = size - start - padding;
            if (count < 1 || count > 480) return new byte[0]; // 60-ms per-packet ceiling
            source = ssrc;
            sequence = incomingSeq;
            var pcm = new byte[count * 2];
            for (int i = 0; i < count; i++) {
                short sample = decode(datagram.get(start + i));
                pcm[i * 2] = (byte) sample;
                pcm[i * 2 + 1] = (byte) (sample >> 8);
            }
            return pcm;
        }
    }

    static short decode(byte value) {
        int a = Byte.toUnsignedInt(value) ^ 0x55;
        int magnitude = (a & 15) << 4;
        int segment = (a & 0x70) >> 4;
        magnitude = segment == 0 ? magnitude + 8 : (magnitude + 0x108) << (segment - 1);
        return (short) ((a & 128) != 0 ? magnitude : -magnitude);
    }

    private static IllegalArgumentException rejected() {
        return new IllegalArgumentException("Unsupported or mismatched device audio answer");
    }
}
