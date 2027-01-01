package io.github.lunasaw.voglander.service.vision.python;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/** A local file generation. No paths, metadata or artifact bytes enter the worker job. */
record LocalPythonArtifact(Path path, Map<String, Object> attributes) {
    /** Only one successful model check is retained per verifier. Re-read after replacement or a pin change. */
    static final class ModelCheck {
        private record Verified(LocalPythonArtifact file, String digest) { }
        private Verified verified;

        synchronized boolean matches(LocalPythonArtifact model, String expected, LocalPythonArtifact... dependencies)
            throws IOException, NoSuchAlgorithmException {
            var candidate = new Verified(model, expected);
            if (!candidate.equals(verified) && !model.digestMatches(expected)) return false;
            for (var dependency : dependencies) if (!dependency.unchanged()) return false;
            if (!model.unchanged()) return false;
            verified = model.cacheable() ? candidate : null;
            return true;
        }
    }

    boolean digestMatches(String expected) throws IOException, NoSuchAlgorithmException {
        var sha256 = MessageDigest.getInstance("SHA-256");
        try (var input = new DigestInputStream(Files.newInputStream(path, NOFOLLOW_LINKS), sha256)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        return expected.equals(HexFormat.of().formatHex(sha256.digest()));
    }

    static LocalPythonArtifact inspect(String configured, String suffix) throws IOException {
        if (configured == null || configured.startsWith("//") || !configured.endsWith(suffix)) {
            throw new IOException("Invalid artifact location");
        }
        var path = Path.of(configured);
        if (!path.isAbsolute() || !path.normalize().equals(path)) throw new IOException("Invalid artifact path");
        return new LocalPythonArtifact(path, readAttributes(path));
    }

    private static Map<String, Object> readAttributes(Path path) throws IOException {
        // macOS exposes temporary directories through the system aliases /tmp and /var.
        var real = path.toRealPath();
        if (!path.equals(real) && !systemAlias(path, real)) throw new IOException("Linked artifact");
        var attributes = Files.readAttributes(path, "unix:isRegularFile,fileKey,size,lastModifiedTime,ctime", NOFOLLOW_LINKS);
        if (!Boolean.TRUE.equals(attributes.get("isRegularFile")) || (long) attributes.get("size") == 0
            || !Files.isReadable(path)) throw new IOException("Unavailable artifact");
        return attributes;
    }

    private static boolean systemAlias(Path path, Path real) {
        return (path.startsWith("/tmp") || path.startsWith("/var"))
            && Files.isSymbolicLink(path.getRoot().resolve(path.getName(0)))
            && real.equals(Path.of("/private" + path));
    }

    boolean unchanged() throws IOException {
        return attributes.equals(readAttributes(path));
    }

    private boolean cacheable() {
        // ctime survives an mtime reset. Rehash if the filesystem only reports coarse timestamps.
        return attributes.get("fileKey") != null && attributes.get("ctime") instanceof FileTime changed
            && changed.toInstant().getNano() % 1_000 != 0;
    }
}
