package io.github.lunasaw.voglander.intergration.wrapper.zlm.embedded;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.github.lunasaw.zlm.entity.PlayUrl;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EmbeddedZlmProcessTest {
    @TempDir Path temp;

    @Test
    void selectsArm64MacOnly() {
        assertNull(EmbeddedZlmProcess.platformIssue("Mac OS X", "aarch64", "26.1"));
        assertNull(EmbeddedZlmProcess.platformIssue("macOS", "arm64", "26"));
        assertEquals("MACOS_TOO_OLD", EmbeddedZlmProcess.platformIssue("Mac OS X", "arm64", "14.4"));
        assertEquals("UNSUPPORTED_PLATFORM", EmbeddedZlmProcess.platformIssue("Mac OS X", "amd64", "26.1"));
        assertEquals("UNSUPPORTED_PLATFORM", EmbeddedZlmProcess.platformIssue("Linux", "aarch64", "26.1"));
        assertEquals("UNSUPPORTED_PLATFORM", EmbeddedZlmProcess.platformIssue("Windows 11", "amd64", "11"));
    }

    @Test
    void rejectsAlteredBinary() throws Exception {
        var fake = Files.writeString(temp.resolve("MediaServer"), "corrupt");
        assertFalse(EmbeddedZlmProcess.validBinary(Files.newInputStream(fake)));
    }

    @Test
    void onlyStopsItsChildAndKeepsRecordings() throws Exception {
        var child = mock(Process.class);
        when(child.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)).thenReturn(true);
        var archive = Files.createFile(temp.resolve("archive.mp4"));
        var dir = Files.createDirectory(temp.resolve("runtime"));
        Files.createFile(dir.resolve("config.ini"));
        var owned = new EmbeddedZlmProcess.Child(child, dir, UUID.randomUUID().toString());
        assertTrue(owned.stop());
        verify(child).destroy();
        verify(child, never()).destroyForcibly();
        assertFalse(Files.exists(dir));
        assertTrue(Files.exists(archive));
    }

    @Test
    void servesBrowserMediaOnDedicatedRtcPort() {
        String ini = EmbeddedZlmProcess.configuration("synthetic", "fake", "http://127.0.0.1:19818", temp);
        assertTrue(ini.contains("[rtc]\nexternIP=127.0.0.1\nport=28000\ntcpPort=28000\n"));
        assertTrue(ini.contains("allow_ip_range=127.0.0.1\n"));
        assertTrue(ini.contains("signalingPort=0\n"));
        assertTrue(ini.contains("icePort=0\n"));
    }

    @Test
    void privateMediaAddressDoesNotOpenZlmAdministration() {
        String address = EmbeddedZlmProcess.mediaAddress("192.168.1.2");
        String ini = EmbeddedZlmProcess.configuration("synthetic", "fake", "http://127.0.0.1:19818", temp, address);
        assertTrue(ini.contains("listen_ip=0.0.0.0\n"));
        assertTrue(ini.contains("externIP=192.168.1.2\n"));
        assertTrue(ini.contains("allow_ip_range=127.0.0.1\n"));
        assertEquals("127.0.0.1", EmbeddedZlmProcess.mediaAddress(""));
        for (String value : new String[] {"0.0.0.0", "203.0.113.4", "192.168.0.256", "example.org", "192.168.0.1\nport=80"}) {
            assertThrows(IllegalArgumentException.class, () -> EmbeddedZlmProcess.mediaAddress(value));
        }
    }

    @Test
    void onlyAdvertisesPrivatePlaybackForItsOwnEmbeddedNode() {
        var lan = new EmbeddedZlmProcess(true, true, "fake", "192.168.1.2");
        var local = new EmbeddedZlmProcess(true, true, "fake", "");
        var original = new PlayUrl();
        original.setHttpFlv("http://127.0.0.1:28082/rtp/cam%20one.live.flv?part=a%2Fb");
        original.setWsFmp4("ws://127.0.0.1:28082/rtp/cam.live.mp4");
        original.setRtsp("rtsp://127.0.0.1:28554/rtp/cam");
        original.setRtmp("rtmp://media.example.org:21935/rtp/cam");
        assertSame(original, local.playbackUrls(EmbeddedZlmProcess.SERVER_ID, original));
        assertSame(original, lan.playbackUrls("remote", original));
        assertNull(lan.playbackUrls(EmbeddedZlmProcess.SERVER_ID, null));

        var urls = lan.playbackUrls(EmbeddedZlmProcess.SERVER_ID, original);
        assertEquals("http://192.168.1.2:28082/rtp/cam%20one.live.flv?part=a%2Fb", urls.getHttpFlv());
        assertEquals("ws://192.168.1.2:28082/rtp/cam.live.mp4", urls.getWsFmp4());
        assertEquals("rtsp://192.168.1.2:28554/rtp/cam", urls.getRtsp());
        assertEquals(original.getRtmp(), urls.getRtmp());
        assertNull(urls.getHls());
        assertTrue(original.getHttpFlv().startsWith(EmbeddedZlmProcess.HOST + "/"));
    }

    @Test
    void usesExistingNodeLifecycleHooks() {
        String ini = EmbeddedZlmProcess.configuration("synthetic", "fake", "http://127.0.0.1:9988/context", temp);
        assertTrue(ini.contains("listen_ip=127.0.0.1"));
        assertTrue(ini.contains("on_stream_changed=http://127.0.0.1:9988/context/index/hook/on_stream_changed"));
        assertTrue(ini.contains("mediaServerId=synthetic"));
        assertTrue(ini.contains("on_server_started=http://127.0.0.1:9988/context/index/hook/on_server_started"));
        assertTrue(ini.contains("on_server_keepalive=http"));
        assertTrue(ini.contains("on_server_exited=http"));
    }

    @Test
    void automaticStartupRespectsProfileAndDependencies() {
        var env = new org.springframework.mock.env.MockEnvironment();
        var local = new EmbeddedZlmProcess(true, true, "fake", "", env);
        assertEquals(local.supported(), local.enabledByDefault());
        env.setActiveProfiles("test");
        assertFalse(new EmbeddedZlmProcess(true, true, "fake", "", env).enabledByDefault());
        env.setProperty("local.zlm.embedded.auto-start", "true");
        assertEquals(local.supported(), new EmbeddedZlmProcess(true, true, "fake", "", env).enabledByDefault());
        assertFalse(new EmbeddedZlmProcess(false, true, "fake", "", env).enabledByDefault());
        assertFalse(new EmbeddedZlmProcess(true, false, "fake", "", env).enabledByDefault());
        env.setProperty("local.zlm.embedded.auto-start", "false");
        assertFalse(new EmbeddedZlmProcess(true, true, "fake", "", env).enabledByDefault());
    }
}
