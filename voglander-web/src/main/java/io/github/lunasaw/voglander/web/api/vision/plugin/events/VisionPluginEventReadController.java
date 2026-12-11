package io.github.lunasaw.voglander.web.api.vision.plugin.events;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.service.vision.plugin.events.VisionPluginEventReader;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.regex.Pattern;

/** Browser clients must use authenticated fetch streaming (not a URL token). */
@RestController
@RequestMapping("/api/v1/vision/plugins/tasks/{task}/events")
@ConditionalOnProperty(prefix = "voglander.vision.plugins", name = "event-read-enabled", havingValue = "true")
public final class VisionPluginEventReadController {
    private static final Pattern CURSOR = Pattern.compile("0|[1-9][0-9]{0,18}");
    private static final MediaType EVENT_STREAM_UTF8 = new MediaType("text", "event-stream", StandardCharsets.UTF_8);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final VisionPluginEventReader reader;
    private final AuthenticatedUserResolver authentication;
    private final ObjectProvider<VisionPluginTaskEventAccess> access;

    public VisionPluginEventReadController(DataSource source, AuthenticatedUserResolver authentication,
        ObjectProvider<VisionPluginTaskEventAccess> access) {
        this.reader = new VisionPluginEventReader(source);
        this.authentication = authentication;
        this.access = access;
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<VisionPluginEventReader.Window> list(
        @PathVariable("task") String task,
        @RequestHeader(value = "Authorization", required = false) String bearer,
        @RequestParam(value = "after", required = false) String after,
        @RequestParam(value = "limit", defaultValue = "50") int limit) {
        var batch = read(task, bearer, after, limit);
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(batch);
    }

    /**
     * Deliberately finite SSE replay: up to one batch, then close. Reconnect with the most recently consumed
     * Last-Event-ID. An idle reply also closes and advises a 2-second retry. No idle thread or database transaction.
     */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<String> stream(
        @PathVariable("task") String task,
        @RequestHeader(value = "Authorization", required = false) String bearer,
        @RequestHeader(value = "Last-Event-ID", required = false) String last,
        @RequestParam(value = "limit", defaultValue = "50") int limit) {
        var batch = read(task, bearer, last, limit);
        var body = new StringBuilder("retry: 2000\n\n");
        try {
            for (var item : batch.events()) {
                body.append("id: ").append(item.cursor()).append("\nevent: vision-detected\ndata: ")
                    .append(JSON.writeValueAsString(item)).append("\n\n");
            }
        } catch (JsonProcessingException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        return ResponseEntity.ok().contentType(EVENT_STREAM_UTF8)
            .header("Cache-Control", "no-store").header("X-Accel-Buffering", "no").body(body.toString());
    }

    private VisionPluginEventReader.Window read(String task, String bearer, String cursor, int limit) {
        var authorized = resolve(task, bearer);
        if (limit < 1 || limit > VisionPluginEventReader.MAX_LIMIT) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid event window");
        }
        var after = cursor(cursor);
        try {
            return reader.read(authorized.site(), authorized.task(), after, limit);
        } catch (SQLException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    private VisionPluginTaskEventAccess.AuthorizedTask resolve(String task, String bearer) {
        UserDTO actor;
        try {
            actor = authentication.resolveBearer(bearer);
        } catch (ServiceException notAuthenticated) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        var provider = access.getIfUnique();
        if (provider == null || !VisionPluginEventReader.validId(task)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return provider.authorize(actor, task).filter(grant -> grant.task().equals(task))
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
    }

    private static long cursor(String value) {
        if (value == null) return 0;
        if (CURSOR.matcher(value).matches()) {
            try { return Long.parseLong(value); } catch (NumberFormatException outOfRange) { /* rejected below */ }
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid event cursor");
    }
}
