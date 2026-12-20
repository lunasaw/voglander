package io.github.lunasaw.voglander.service.live;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.stream.Stream;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Filesystem boundary for trusted, append-only ZLM mounts. Never follows a symlink below a configured root. */
@Component
@ConditionalOnProperty(name = "voglander.recording-archives.enabled", havingValue = "true")
class RecordingArchiveMount {
    record Metadata(long durationMs, long bytes, String fingerprint) {}

    String identity(Path root) throws IOException {
        var attributes = checked(root);
        // A detached mount can leave the empty mount point in place. Require the ZLM subtree as well.
        var recordings = checked(root.resolve("record"));
        if (!attributes.isDirectory() || attributes.fileKey() == null
            || !recordings.isDirectory() || recordings.fileKey() == null) throw new IOException("Unknown mount identity");
        return root + "/" + attributes.fileKey() + "/" + recordings.fileKey();
    }

    Stream<String> entries(Path directory) throws IOException {
        try {
            if (!checked(directory).isDirectory()) throw new IOException("Invalid archive directory");
            return Files.list(directory).map(path -> path.getFileName().toString());
        } catch (NoSuchFileException absent) {
            return Stream.empty();
        }
    }

    Metadata inspect(Path path) throws IOException {
        var before = file(path);
        try (var channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long duration = Mp4ArchiveDuration.read(channel).toMillis();
            if (duration < 1) throw new IOException("Invalid archive duration");
            return new Metadata(duration, before.size(), fingerprint(path, before, channel));
        }
    }

    /** Return the same open file descriptor whose identity and bytes were checked, even on a Range request. */
    InputStream open(Path path, String expected) throws IOException {
        var before = file(path);
        var channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        try {
            if (!expected.equals(fingerprint(path, before, channel))) throw new IOException("Archive changed");
            channel.position(0);
            return Channels.newInputStream(channel);
        } catch (IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
    }

    private static String fingerprint(Path path, BasicFileAttributes before, FileChannel channel) throws IOException {
        var hash = digest();
        var buffer = ByteBuffer.allocate(65536);
        channel.position(0);
        while (channel.read(buffer) > 0) {
            hash.update(buffer.flip());
            buffer.clear();
            if (channel.position() > before.size()) throw new IOException("Growing archive");
        }
        var after = file(path);
        if (channel.position() != before.size() || !before.fileKey().equals(after.fileKey())
            || before.size() != after.size() || !before.lastModifiedTime().equals(after.lastModifiedTime())) {
            throw new IOException("Unstable archive");
        }
        String identity = before.fileKey() + "/" + before.creationTime() + "/" + before.lastModifiedTime();
        hash.update(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(hash.digest());
    }

    static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static BasicFileAttributes checked(Path path) throws IOException {
        if (!path.equals(path.toRealPath())) throw new IOException("Archive path mismatch");
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private static BasicFileAttributes file(Path path) throws IOException {
        var attributes = checked(path);
        if (!attributes.isRegularFile() || attributes.size() == 0 || attributes.fileKey() == null) {
            throw new IOException("Invalid archive file");
        }
        return attributes;
    }
}
