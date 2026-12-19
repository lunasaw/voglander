package io.github.lunasaw.voglander.web.api.live.controller;

import java.io.IOException;

import io.github.lunasaw.voglander.service.live.RecordingArchiveService;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpRange;
import org.springframework.util.StreamUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The only archive method that accepts a single-segment media grant instead of a console Bearer token. */
@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.recording-archives.enabled", havingValue = "true")
public class RecordingArchiveContentController {
    private final RecordingArchiveService archives;

    @GetMapping("/api/v1/recording-archives/file/{key}")
    @Operation(summary = "持有效票据读取已授权片段，支持单个字节范围")
    public void file(@PathVariable String key, @RequestParam(required = false) String ticket,
                     HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        try (var playback = archives.open(key, ticket)) {
            long size = playback.size();
            long start = 0;
            long end = size - 1;
            response.setHeader("Accept-Ranges", "bytes");
            var ranges = request.getHeaders("Range");
            if (ranges.hasMoreElements()) {
                try {
                    var parsed = HttpRange.parseRanges(ranges.nextElement());
                    if (parsed.size() != 1 || ranges.hasMoreElements()) throw new IllegalArgumentException();
                    start = parsed.get(0).getRangeStart(size);
                    end = parsed.get(0).getRangeEnd(size);
                    if (start < 0 || start > end || start >= size) throw new IllegalArgumentException();
                } catch (IllegalArgumentException invalid) {
                    response.setStatus(416);
                    response.setHeader("Content-Range", "bytes */" + size);
                    return;
                }
                response.setStatus(206);
                response.setHeader("Content-Range", "bytes " + start + "-" + end + "/" + size);
            }
            response.setContentType("video/mp4");
            response.setContentLengthLong(end - start + 1);
            if (!"HEAD".equals(request.getMethod())) {
                StreamUtils.copyRange(playback.input(), response.getOutputStream(), start, end);
            }
        } catch (RuntimeException | IOException unavailable) {
            if (response.isCommitted()) throw new IOException("Playback interrupted");
            response.resetBuffer();
            response.setContentLengthLong(0);
            response.setStatus(404);
        }
    }
}
