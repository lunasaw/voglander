package io.github.lunasaw.voglander.intergration.wrapper.image.zlm;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import io.github.lunasaw.voglander.client.domain.image.MediaSnapshotCommand;
import io.github.lunasaw.voglander.client.domain.image.SnapshotContent;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.entity.req.SnapshotReq;
import io.github.lunasaw.zlm.node.service.NodeService;

class ZlmMediaSnapshotAdapterTest {

    @Test
    void capture_shouldUseResolvedNodeAndStrictSnapshotOptions_thenDeleteOwnedFileOnClose() throws Exception {
        NodeService nodeService = mock(NodeService.class);
        ZlmNode node = node("node-1", "http://zlm", "secret");
        when(nodeService.getAvailableNode("node-1")).thenReturn(node);
        ZlmMediaSnapshotAdapter adapter = new ZlmMediaSnapshotAdapter(nodeService);
        AtomicReference<SnapshotReq> requestRef = new AtomicReference<>();

        try (MockedStatic<ZlmRestService> zlm = mockStatic(ZlmRestService.class)) {
            zlm.when(() -> ZlmRestService.getSnap(any(String.class), any(String.class), any(SnapshotReq.class)))
                .thenAnswer(invocation -> {
                    SnapshotReq request = invocation.getArgument(2);
                    requestRef.set(request);
                    Files.writeString(Path.of(request.getSavePath()), "jpeg-bytes");
                    return request.getSavePath();
                });

            SnapshotContent content = adapter.capture(new MediaSnapshotCommand("node-1", "rtsp://camera/live", 15));
            Path ownedPath = Path.of(requestRef.get().getSavePath());
            assertTrue(Files.isRegularFile(ownedPath));
            assertNotNull(content);
            assertTrue(content.contentLength() > 0);
            assertTrue(ownedPath.isAbsolute());
            assertTrue(ownedPath.normalize().equals(ownedPath));
            content.close();
            assertFalse(Files.exists(ownedPath));

            SnapshotReq request = requestRef.get();
            assertTrue(request.getUrl().equals("rtsp://camera/live"));
            assertTrue(request.getTimeoutSec() == 15);
            assertTrue(request.getExpireSec() == 0);
            verify(nodeService).getAvailableNode("node-1");
        }
    }

    @Test
    void capture_shouldRejectEscapedOrEmptyReturnedPath_andCleanTemporaryFile() {
        NodeService nodeService = mock(NodeService.class);
        when(nodeService.getAvailableNode("node-1")).thenReturn(node("node-1", "http://zlm", "secret"));
        ZlmMediaSnapshotAdapter adapter = new ZlmMediaSnapshotAdapter(nodeService);
        AtomicReference<Path> owned = new AtomicReference<>();

        try (MockedStatic<ZlmRestService> zlm = mockStatic(ZlmRestService.class)) {
            zlm.when(() -> ZlmRestService.getSnap(any(String.class), any(String.class), any(SnapshotReq.class)))
                .thenAnswer(invocation -> {
                    Path path = Path.of(invocation.<SnapshotReq>getArgument(2).getSavePath());
                    owned.set(path);
                    Files.writeString(path, "nonempty");
                    return path.resolveSibling("outside.jpg").toString();
                });
            MediaSnapshotCommand command = new MediaSnapshotCommand("node-1", "http://camera/live", 15);
            assertThrows(IOException.class, () -> adapter.capture(command));
            assertFalse(Files.exists(owned.get()));

            returnSnapshot(zlm, owned, new byte[0]);
            assertThrows(IOException.class, () -> adapter.capture(command));
            assertFalse(Files.exists(owned.get()));
        }
    }

    @Test
    void capture_shouldFailBeforeCallingZlmWhenNodeIsUnavailable() {
        NodeService nodeService = mock(NodeService.class);
        when(nodeService.getAvailableNode("missing")).thenReturn(null);
        ZlmMediaSnapshotAdapter adapter = new ZlmMediaSnapshotAdapter(nodeService);
        try (MockedStatic<ZlmRestService> zlm = mockStatic(ZlmRestService.class)) {
            assertThrows(java.io.IOException.class,
                () -> adapter.capture(new MediaSnapshotCommand("missing", "http://camera/live", 15)));
            zlm.verifyNoInteractions();
        }
    }

    @Test
    void capture_shouldRejectExactDefaultSnapshotDigestAndDeleteTemporaryFile() throws Exception {
        var adapter = adapterWithNode();
        AtomicReference<Path> owned = new AtomicReference<>();
        byte[] png = sameSizePng();
        MessageDigest digest = defaultSnapshotDigest();
        try (var zlm = mockStatic(ZlmRestService.class);
             var digests = mockStatic(MessageDigest.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            returnSnapshot(zlm, owned, png);
            digests.when(() -> MessageDigest.getInstance("SHA-256")).thenReturn(digest);
            var command = MediaSnapshotCommand.forImageCollection("node-1", "http://camera/live.flv?key=private", 15);
            IOException error = assertThrows(IOException.class, () -> {
                try (var ignored = adapter.capture(command)) { }
            });
            assertEquals("ZLM returned its default snapshot placeholder", error.getMessage());
            verify(digest).digest(png);
            assertFalse(Files.exists(owned.get()));
        }
    }

    @Test
    void capture_shouldPreserveDefaultSnapshotForExistingCallers() throws Exception {
        var adapter = adapterWithNode();
        AtomicReference<Path> owned = new AtomicReference<>();
        byte[] png = sameSizePng();
        MessageDigest digest = defaultSnapshotDigest();
        try (var zlm = mockStatic(ZlmRestService.class);
             var digests = mockStatic(MessageDigest.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            returnSnapshot(zlm, owned, png);
            digests.when(() -> MessageDigest.getInstance("SHA-256")).thenReturn(digest);
            var command = new MediaSnapshotCommand("node-1", "http://camera/live.flv?key=private", 15);
            try (var snapshot = adapter.capture(command)) {
                assertArrayEquals(png, snapshot.inputStream().readAllBytes());
            }
            assertFalse(Files.exists(owned.get()));
            org.mockito.Mockito.verifyNoInteractions(digest);
        }
    }

    @Test
    void capture_shouldPreserveDifferentPngOfSameLengthAndDimensions() throws Exception {
        var adapter = adapterWithNode();
        AtomicReference<Path> owned = new AtomicReference<>();
        byte[] png = sameSizePng();
        try (var zlm = mockStatic(ZlmRestService.class)) {
            returnSnapshot(zlm, owned, png);
            var command = MediaSnapshotCommand.forImageCollection("node-1", "http://camera/hls.m3u8", 15);
            try (var snapshot = adapter.capture(command)) {
                assertEquals(47_255, snapshot.contentLength());
                byte[] actual = snapshot.inputStream().readAllBytes();
                assertArrayEquals(png, actual);
                var decoded = ImageIO.read(new ByteArrayInputStream(actual));
                assertEquals(1024, decoded.getWidth());
                assertEquals(512, decoded.getHeight());
            }
            assertFalse(Files.exists(owned.get()));
        }
    }

    private static ZlmMediaSnapshotAdapter adapterWithNode() {
        NodeService nodes = mock(NodeService.class);
        when(nodes.getAvailableNode("node-1")).thenReturn(node("node-1", "http://zlm", "secret"));
        return new ZlmMediaSnapshotAdapter(nodes);
    }

    private static MessageDigest defaultSnapshotDigest() {
        // The actual logo stays in the ZLM image. Supply only its verified SHA-256 here.
        MessageDigest digest = mock(MessageDigest.class);
        when(digest.digest(any(byte[].class))).thenReturn(HexFormat.of().parseHex(
            "6f65f2ae557b45827bb84f18b5bd2ccf3c12100061aaaa0cfcb3f04cb574bf2c"));
        return digest;
    }

    private static void returnSnapshot(MockedStatic<ZlmRestService> zlm, AtomicReference<Path> owned, byte[] bytes) {
        zlm.when(() -> ZlmRestService.getSnap(any(String.class), any(String.class), any(SnapshotReq.class)))
            .thenAnswer(invocation -> {
                Path path = Path.of(invocation.<SnapshotReq>getArgument(2).getSavePath());
                owned.set(path);
                Files.write(path, bytes);
                return path.toString();
            });
    }

    private static byte[] sameSizePng() throws IOException {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(1024, 512, BufferedImage.TYPE_INT_RGB), "png", out);
        byte[] png = out.toByteArray();
        // A private ancillary chunk before IEND makes an exact-length, still decodable PNG.
        int end = png.length - 12;
        ByteBuffer padded = ByteBuffer.allocate(47_255);
        int extra = padded.capacity() - png.length - 12;
        padded.put(png, 0, end).putInt(extra).putInt(0x76704167); // vpAg
        CRC32 crc = new CRC32();
        crc.update(padded.array(), end + 4, extra + 4);
        padded.position(end + 8 + extra).putInt((int) crc.getValue()).put(png, end, 12);
        return padded.array();
    }

    private static ZlmNode node(String id, String host, String secret) {
        ZlmNode node = new ZlmNode();
        node.setServerId(id);
        node.setHost(host);
        node.setSecret(secret);
        node.setEnabled(true);
        return node;
    }
}
