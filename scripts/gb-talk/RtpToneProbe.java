package io.github.lunasaw.voglander.intergration.wrapper.gb28181.talk;

import java.net.*;
import java.nio.*;
import java.nio.file.*;
import java.util.Arrays;

/** Linux/JDK smoke: independent sockets and a 1-kHz deterministic PCM fixture. */
public class RtpToneProbe {
    public static void main(String[] args) throws Exception {
        var localhost = (Inet4Address) InetAddress.getByName("127.0.0.1");
        try (var source = new DatagramSocket(0, localhost); var device = new DatagramSocket(0, localhost)) {
            device.setSoTimeout(1500);
            String sdp = "v=0\r\nc=IN IP4 127.0.0.1\r\nm=audio " + device.getLocalPort()
                + " RTP/AVP 8\r\na=recvonly\r\na=rtpmap:8 PCMA/8000\r\n";
            var dest = GbTalkRtp.answer(sdp, localhost);
            try {
                GbTalkRtp.answer(sdp, localhost, true);
                throw new AssertionError("Receive-only answers cannot pass as duplex");
            } catch (IllegalArgumentException expected) { /* expected */ }
            if (!dest.equals(GbTalkRtp.answer(sdp.replace("a=recvonly", "a=sendrecv"), localhost, true)))
                throw new AssertionError("Duplex answer changed the negotiated destination");

            for (String invalid : new String[]{
                sdp.replace("127.0.0.1", "127.0.0.2"), sdp.replace("a=recvonly", "a=sendonly"),
                sdp.replace("RTP/AVP 8", "RTP/AVP 0"), sdp.replace("PCMA/8000", "PCMA/16000")}) {
                try { GbTalkRtp.answer(invalid, localhost); } catch (IllegalArgumentException expected) { continue; }
                throw new AssertionError("Invalid SDP was accepted");
            }
            var tx = new GbTalkRtp(source, dest, 987654321);
            var raw = ByteBuffer.allocate(16000).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < 8000; i++)
                raw.putShort((short) Math.round(12000 * Math.sin(Math.PI * i / 4)));
            try (var output = Files.newOutputStream(Path.of(args[0]))) {
                int previousSeq = -1, previousTs = 0;
                for (int i = 0; i < 50; i++) {
                    tx.send(raw.array(), i * GbTalkRtp.PCM_BYTES);
                    var packet = new DatagramPacket(new byte[512], 512);
                    device.receive(packet);
                    if (packet.getLength() != 172 || packet.getPort() != source.getLocalPort()) throw new AssertionError();
                    var header = ByteBuffer.wrap(packet.getData());
                    if ((header.get() & 0xff) != 0x80 || (header.get() & 0xff) != (i == 0 ? 0x88 : 8))
                        throw new AssertionError();
                    int seq = Short.toUnsignedInt(header.getShort());
                    int ts = header.getInt();
                    if (header.getInt() != 987654321 || (i != 0 &&
                        (seq != ((previousSeq + 1) & 0xffff) || ts - previousTs != 160))) throw new AssertionError();
                    previousSeq = seq;
                    previousTs = ts;
                    output.write(Arrays.copyOfRange(packet.getData(), 12, 172));
                }
            }
        }
    }
}
