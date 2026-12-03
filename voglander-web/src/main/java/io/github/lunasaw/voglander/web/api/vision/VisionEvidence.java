package io.github.lunasaw.voglander.web.api.vision;

import io.github.lunasaw.voglander.client.domain.image.ImagePromoteCommand;
import io.github.lunasaw.voglander.client.domain.image.ImageStageCommand;
import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.nio.file.FileAlreadyExistsException;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Synthetic evidence uses the existing provider port; neither the worker nor the browser chooses storage keys. */
@RestController
@ConditionalOnProperty(name = "voglander.vision.enabled", havingValue = "true")
public class VisionEvidence {
    static final int LIMIT = 8 * 1024 * 1024;
    private final ImageStorageService storage;
    private final ImageProperties config;
    private final String token;

    public VisionEvidence(ImageStorageService storage, ImageProperties config,
                          @Value("${voglander.vision.internal-token:}") String token) {
        if (token.length() < 32) throw new IllegalArgumentException("Missing independent synthetic vision internal token");
        this.storage = storage;
        this.config = config;
        this.token = token;
    }

    static String key(String id) {
        if (!id.matches("[0-9a-f]{32}\\.(jpg|mp4)")) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return "images/vision/" + id;
    }

    private void authorize(HttpServletRequest request) {
        String supplied = request.getHeader("X-Vision-Token");
        if (!"127.0.0.1".equals(request.getRemoteAddr()) || supplied == null ||
            !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }

    @PutMapping("/internal/vision-evidence/{id}")
    public ResponseEntity<Void> put(@PathVariable("id") String id, HttpServletRequest request) throws IOException {
        authorize(request);
        String key = key(id);
        long size = request.getContentLengthLong();
        if (size <= 0 || size > LIMIT) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        var staged = storage.stage(new ImageStageCommand(id, config.getStorage().getWorkerNode(), LIMIT),
            request.getInputStream());
        try {
            if (staged.fileSize() != size) throw new IOException("Incomplete synthetic evidence upload");
            storage.promote(new ImagePromoteCommand(staged.stagingKey(), key));
        } catch (FileAlreadyExistsException retry) {
            // Idempotency for retried writes of a worker-generated unique ID.
        } finally {
            storage.discardStaged(staged.stagingKey());
        }
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/internal/vision-evidence/{id}")
    public ResponseEntity<byte[]> get(@PathVariable("id") String id, HttpServletRequest request) throws IOException {
        authorize(request);
        return fetch(id);
    }

    @DeleteMapping("/internal/vision-evidence/{id}")
    public ResponseEntity<Void> delete(@PathVariable("id") String id, HttpServletRequest request) throws IOException {
        authorize(request);
        storage.delete(key(id));
        return ResponseEntity.noContent().build();
    }

    public ResponseEntity<byte[]> fetch(String id) throws IOException {
        String storageKey = key(id);
        try (var media = storage.open(storageKey)) {
            if (media.contentLength() > LIMIT) throw new IOException("Synthetic evidence size exceeded");
            byte[] bytes = media.inputStream().readNBytes(LIMIT+1);
            if (bytes.length != media.contentLength()) throw new IOException("Incomplete synthetic evidence");
            return ResponseEntity.ok().contentType(id.endsWith(".jpg") ? MediaType.IMAGE_JPEG : MediaType.valueOf("video/mp4"))
                .cacheControl(CacheControl.noStore()).body(bytes);
        } catch (NoSuchFileException missing) {
            return ResponseEntity.notFound().build();
        } catch (IOException problem) {
            if (!storage.exists(storageKey)) return ResponseEntity.notFound().build();
            throw problem;
        }
    }

}
