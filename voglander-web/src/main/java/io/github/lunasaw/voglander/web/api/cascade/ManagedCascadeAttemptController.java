package io.github.lunasaw.voglander.web.api.cascade;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import io.github.lunasaw.voglander.repository.cascade.CascadeAttemptStore.Leg;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;

/**
 * Registration only. Does not attest media, authorize SIP, or release any resource.
 *
 * <p>The peer decides whether to emit an INVITE from this response alone, so every rejection and
 * every unverifiable dependency is answered with its own non-2xx status. The shared advice in
 * {@code GlobalExceptionHandler} renders domain exceptions as a 200 envelope, which would read as
 * a successful registration, so this endpoint keeps its own handlers.
 */
@Slf4j
@RestController
@RequestMapping("/internal/cascade/v1/attempts")
@ConditionalOnProperty(name = "voglander.cascade.managed-peer.enabled", havingValue = "true")
public class ManagedCascadeAttemptController {
    private static final Pattern SITE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}");
    private static final Pattern FINGERPRINT = Pattern.compile("[0-9a-f]{64}");
    private static final String CLIENT_CERT = "jakarta.servlet.request.X509Certificate";

    private final JdbcTemplate jdbc;
    private final String localSite;
    private final String peerSite;
    private final Leg peerRole;
    private final byte[] peerPin;

    public ManagedCascadeAttemptController(DataSource dataSource,
        @Value("${voglander.cascade.managed-peer.local-site:}") String localSite,
        @Value("${voglander.cascade.managed-peer.peer-site:}") String peerSite,
        @Value("${voglander.cascade.managed-peer.local-role:}") String localRole,
        @Value("${voglander.cascade.managed-peer.peer-cert-sha256:}") String peerCertPin) {
        if (!SITE.matcher(localSite).matches() || !SITE.matcher(peerSite).matches()
            || localSite.equalsIgnoreCase(peerSite) || !FINGERPRINT.matcher(peerCertPin).matches()) {
            throw new IllegalArgumentException("Managed cascade requires explicit distinct sites and a SHA-256 certificate pin");
        }
        this.peerRole = Leg.valueOf(localRole) == Leg.UPPER ? Leg.LOWER : Leg.UPPER;
        this.jdbc = new JdbcTemplate(dataSource);
        this.localSite = localSite;
        this.peerSite = peerSite;
        this.peerPin = HexFormat.of().parseHex(peerCertPin);
    }

    @PostMapping("/{attempt}")
    public ResponseEntity<Registration> register(HttpServletRequest request, @PathVariable("attempt") String attempt,
                                                 @RequestBody Map<String, Object> input) {
        authenticate(request);
        UUID id = canonicalUuid(attempt);
        if (!input.keySet().equals(Set.of("peerOwnerEpoch", "role", "site"))
            || !peerRole.name().equals(input.get("role")) || !peerSite.equals(input.get("site"))
            || !(input.get("peerOwnerEpoch") instanceof String peerOwnerEpoch)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        UUID owner = canonicalUuid(peerOwnerEpoch);
        try {
            jdbc.update("INSERT INTO tb_cascade_peer_offer (attempt_id,local_site,peer_site,peer_role,peer_owner_epoch)"
                + " VALUES (?,?,?,?,?)", id.toString(), localSite, peerSite, peerRole.name(), owner.toString());
        } catch (DataAccessException writeError) {
            if (!isDuplicateInsert(writeError)) {
                throw writeError;
            }
            Optional<UUID> stored = storedOwner(id);
            if (stored.isEmpty()) {
                throw writeError;
            }
            if (!stored.orElseThrow().equals(owner)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            }
        }
        return receipt("REGISTERED");
    }

    @GetMapping("/{attempt}")
    public ResponseEntity<Registration> status(HttpServletRequest request, @PathVariable("attempt") String attempt) {
        authenticate(request);
        return receipt(storedOwner(canonicalUuid(attempt)).isPresent() ? "REGISTERED" : "UNKNOWN");
    }

    private static boolean isDuplicateInsert(DataAccessException error) {
        if (error instanceof DuplicateKeyException) {
            return true;
        }
        return error instanceof UncategorizedSQLException uncategorized
            && uncategorized.getSQLException() instanceof SQLiteException sqlite
            && (sqlite.getResultCode() == SQLiteErrorCode.SQLITE_CONSTRAINT_PRIMARYKEY
                || sqlite.getResultCode() == SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE);
    }

    private Optional<UUID> storedOwner(UUID id) {
        return jdbc.query("SELECT peer_owner_epoch FROM tb_cascade_peer_offer"
                + " WHERE attempt_id=? AND local_site=? AND peer_site=? AND peer_role=?",
            (rs, row) -> UUID.fromString(rs.getString(1)), id.toString(), localSite, peerSite, peerRole.name())
            .stream().findFirst();
    }

    private void authenticate(HttpServletRequest request) {
        if (request.isSecure() && request.getAttribute(CLIENT_CERT) instanceof X509Certificate[] chain
            && chain.length > 0 && chain[0] != null) {
            try {
                chain[0].checkValidity();
                byte[] received = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                if (MessageDigest.isEqual(peerPin, received)) {
                    return;
                }
            } catch (GeneralSecurityException ignored) {
                // Invalid and untrusted clients are deliberately indistinguishable here.
            }
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Rejection> rejected(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).header("Cache-Control", "no-store")
            .body(new Rejection("REJECTED"));
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<Rejection> unavailable(DataAccessException error) {
        log.error("Managed cascade attempt registration is unavailable", error);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Cache-Control", "no-store")
            .body(new Rejection("UNAVAILABLE"));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Rejection> unreadable(HttpMessageNotReadableException error) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).header("Cache-Control", "no-store")
            .body(new Rejection("REJECTED"));
    }

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<Rejection> failed(RuntimeException error) {
        log.error("Managed cascade attempt registration failed", error);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).header("Cache-Control", "no-store")
            .body(new Rejection("UNAVAILABLE"));
    }

    private static UUID canonicalUuid(String text) {
        try {
            UUID id = UUID.fromString(text);
            if (id.toString().equals(text) && (id.getMostSignificantBits() != 0 || id.getLeastSignificantBits() != 0)) {
                return id;
            }
        } catch (IllegalArgumentException | NullPointerException ignored) {
            // Invalid identifier.
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }

    private static ResponseEntity<Registration> receipt(String status) {
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(new Registration(status));
    }

    public record Registration(String registration) {}

    public record Rejection(String rejection) {}
}
