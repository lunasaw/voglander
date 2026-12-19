package io.github.lunasaw.voglander.service.live;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Only operator-provisioned, private POSIX quarantine directories support destructive actions. */
@Component
@ConditionalOnProperty(name = {"voglander.recording-archives.enabled", "voglander.recording-storage.enabled"}, havingValue = "true")
class RecordingStorageVolume {
    private static final Set<PosixFilePermission> PRIVATE = Set.of(PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);

    record Space(long total, long usable) {}
    private record Identity(Object fileKey, long bytes, FileTime created, FileTime modified) {}

    Space space(Path root) throws IOException {
        var store = Files.getFileStore(root);
        long total = store.getTotalSpace();
        long usable = store.getUsableSpace();
        require(total > 0 && usable >= 0 && usable <= total);
        return new Space(total, usable);
    }

    interface Isolation extends AutoCloseable {
        Path move() throws IOException;
        void delete() throws IOException;
        @Override void close() throws IOException;
    }

    Isolation prepare(Path root, Path file, String key) throws IOException {
        Path vault = root.resolve(".voglander-recording-quarantine");
        require(key.matches("[a-f0-9]{64}") && file.startsWith(root.resolve("record/record-plan"))
            && file.equals(file.toRealPath()) && vault.equals(vault.toRealPath())
            && PRIVATE.equals(Files.getPosixFilePermissions(vault, LinkOption.NOFOLLOW_LINKS))
            && Files.getOwner(vault, LinkOption.NOFOLLOW_LINKS).equals(
                vault.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(System.getProperty("user.name"))));
        var from = directory(file.getParent());
        try {
            var to = directory(vault);
            try {
                Path target = vault.resolve(key + ".mp4");
                requireAbsent(to, target.getFileName());
                Identity identity = singleFile(from, file);
                return new Isolation() {
                    @Override
                    public Path move() throws IOException {
                        require(identity.equals(singleFile(from, file)));
                        requireAbsent(to, target.getFileName());
                        from.move(file.getFileName(), to, target.getFileName());
                        require(identity.equals(singleFile(to, target)));
                        return target;
                    }

                    @Override
                    public void delete() throws IOException {
                        require(identity.equals(singleFile(to, target)));
                        to.deleteFile(target.getFileName());
                    }

                    @Override
                    public void close() throws IOException {
                        try { to.close(); } finally { from.close(); }
                    }
                };
            } catch (IOException | RuntimeException failure) {
                to.close();
                throw failure;
            }
        } catch (IOException | RuntimeException failure) {
            from.close();
            throw failure;
        }
    }

    private static SecureDirectoryStream<Path> directory(Path directory) throws IOException {
        var stream = Files.newDirectoryStream(directory);
        if (stream instanceof SecureDirectoryStream<Path> secure) return secure;
        stream.close();
        throw new IOException("Secure directory handles unavailable");
    }

    private static Identity singleFile(SecureDirectoryStream<Path> parent, Path path) throws IOException {
        var file = attributes(parent, path.getFileName());
        require(file.isRegularFile() && file.fileKey() != null && path.equals(path.toRealPath())
            && file.fileKey().equals(Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey())
            && Integer.valueOf(1).equals(Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS)));
        return new Identity(file.fileKey(), file.size(), file.creationTime(), file.lastModifiedTime());
    }

    private static BasicFileAttributes attributes(SecureDirectoryStream<Path> parent, Path name) throws IOException {
        return parent.getFileAttributeView(name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
    }

    private static void requireAbsent(SecureDirectoryStream<Path> parent, Path name) throws IOException {
        try {
            attributes(parent, name);
            throw new IOException("Quarantine entry already exists");
        } catch (NoSuchFileException empty) {
            // No other writer is permitted in this directory. The database pin serializes this exact key.
        }
    }

    private static void require(boolean condition) throws IOException {
        if (!condition) throw new IOException("Storage identity unavailable");
    }
}
