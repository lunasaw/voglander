package io.github.lunasaw.voglander.web.api.cascade;

import java.net.*;
import java.nio.charset.StandardCharsets;
import javax.sip.*;
import io.github.lunasaw.sip.common.layer.SipLayer;
import io.github.lunasaw.sip.common.entity.*;
import io.github.lunasaw.sip.common.transmit.SipSender;
import javax.sip.message.Request;
public final class ManagedCascadeSipWireFixture {
  public static void main(String[] args) {
    try {
      verify();
      System.exit(0);
    } catch (Throwable error) {
      error.printStackTrace();
      System.exit(1);
    }
  }

  private static void verify() throws Exception {
    String ip = "127.0.0.1", upper = "34020000002000000099", channel = "34020000001320000991";
    InetAddress local = InetAddress.getByName(ip);
    try(var receiver = new DatagramSocket(0, local)) {
      int sourcePort;
      try(var reserve = new DatagramSocket(0, local)) { sourcePort = reserve.getLocalPort(); }
      SipLayer layer = new SipLayer();
      SipListener listener = new SipListener() {
        public void processRequest(RequestEvent e) {}
        public void processResponse(ResponseEvent e) {}
        public void processTimeout(TimeoutEvent e) {}
        public void processIOException(IOExceptionEvent e) {}
        public void processTransactionTerminated(TransactionTerminatedEvent e) {}
        public void processDialogTerminated(DialogTerminatedEvent e) {}
      };
      try {
        layer.addListeningPoint(ip, sourcePort, listener, false);
        var from = FromDevice.getInstance(upper, ip, sourcePort);
        String fromTag = "managed-" + java.util.UUID.randomUUID();
        from.setFromTag(fromTag);
        var to = ToDevice.getInstance(channel, ip, receiver.getLocalPort());
        String ssrc = "0123456789", callId = java.util.UUID.randomUUID() + "@managed.test";
        int rtpPort = 25000;
        String sdp = "v=0\r\no=" + upper + " 0 0 IN IP4 " + ip + "\r\ns=Play\r\nc=IN IP4 " + ip
            + "\r\nt=0 0\r\nm=video " + rtpPort + " RTP/AVP 96\r\na=recvonly\r\na=rtpmap:96 PS/90000\r\ny=" + ssrc + "\r\n";
        String got = SipSender.request(from, to, Request.INVITE).content(sdp)
          .subject(channel + ":" + ssrc + "," + upper + ":0").callId(callId).send();
        receiver.setSoTimeout(3500);
        DatagramPacket p = new DatagramPacket(new byte[8192], 8192); receiver.receive(p);
        String wire = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
        if (!callId.equals(got) || !wire.contains("Call-ID: " + callId + "\r\n")
            || !wire.startsWith("INVITE sip:" + channel + "@")
            || !wire.contains("Subject: " + channel + ":" + ssrc + "," + upper + ":0")
            || !wire.lines().anyMatch(line -> line.startsWith("From:") && line.endsWith(";tag=" + fromTag))
            || !wire.substring(wire.indexOf("\r\n\r\n") + 4).equals(sdp) || p.getPort() != sourcePort) {
          throw new AssertionError("Unexpected INVITE framing or identity");
        }
        System.out.println("REAL_SIP_INVITE_PASS dependency=sip-common:1.8.10 transport=UDP preallocated_callid_on_wire=true from_port=true channel=true subject_ssrc=true preallocated_from_tag=true exact_sdp_octets=true");
      } finally { layer.destroy(); }
    }
  }
}
