package io.github.lunasaw.voglander.web.api.cascade;

import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import io.github.lunasaw.voglander.manager.manager.CascadePeerOfferManager;
import io.github.lunasaw.voglander.repository.cascade.CascadePeerOfferStore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import org.mockito.ArgumentMatchers;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class ManagedCascadeOfferWriteTest {
    private final UUID attempt = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final HttpServletRequest request = mock(HttpServletRequest.class);
    private ManagedCascadeAttemptController controller;

    @BeforeEach
    void setUp() throws Exception {
        byte[] encoded = {1, 2, 3};
        var certificate = mock(X509Certificate.class);
        when(certificate.getEncoded()).thenReturn(encoded);
        when(request.isSecure()).thenReturn(true);
        when(request.getAttribute("jakarta.servlet.request.X509Certificate"))
            .thenReturn(new X509Certificate[] {certificate});
        String pin = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encoded));
        var offers = new CascadePeerOfferManager(new CascadePeerOfferStore(jdbc));
        controller = new ManagedCascadeAttemptController(offers, "local", "peer", "UPPER", pin);
    }

    @Test
    void storageFailurePropagatesWithoutReadingBack() {
        var failure = new DataAccessResourceFailureException("storage unavailable");
        assertStorageFailure(failure);
    }

    @Test
    void sqliteCheckViolationPropagatesWithoutReadingBack() {
        assertStorageFailure(sqliteError(SQLiteErrorCode.SQLITE_CONSTRAINT_CHECK));
    }

    private void assertStorageFailure(DataAccessException failure) {
        when(jdbc.update(startsWith("INSERT"), any(Object[].class))).thenThrow(failure);

        var error = assertThrows(DataAccessException.class, this::register);
        assertSame(failure, error);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, controller.unavailable(error).getStatusCode());
        verify(jdbc).update(startsWith("INSERT"), any(Object[].class));
        verifyNoMoreInteractions(jdbc);
    }

    @Test
    void duplicateInsertWithMatchingStoredOwnerIsIdempotent() {
        assertDuplicateIsIdempotent(new DuplicateKeyException("duplicate offer"));
    }

    @ParameterizedTest
    @EnumSource(value = SQLiteErrorCode.class, names = {"SQLITE_CONSTRAINT_PRIMARYKEY", "SQLITE_CONSTRAINT_UNIQUE"})
    void sqliteDuplicateWithMatchingStoredOwnerIsIdempotent(SQLiteErrorCode code) {
        assertDuplicateIsIdempotent(sqliteError(code));
    }

    private static UncategorizedSQLException sqliteError(SQLiteErrorCode code) {
        return new UncategorizedSQLException("insert offer", null, new SQLiteException("constraint", code));
    }

    private void assertDuplicateIsIdempotent(DataAccessException failure) {
        when(jdbc.update(startsWith("INSERT"), any(Object[].class))).thenThrow(failure);
        when(jdbc.query(anyString(), ArgumentMatchers.<RowMapper<UUID>>any(),
            any(Object[].class))).thenReturn(List.of(owner));

        assertEquals("REGISTERED", register().registration());
    }

    private ManagedCascadeAttemptController.Registration register() {
        return controller.register(request, attempt.toString(),
            Map.of("site", "peer", "role", "LOWER", "peerOwnerEpoch", owner.toString())).getBody();
    }
}
