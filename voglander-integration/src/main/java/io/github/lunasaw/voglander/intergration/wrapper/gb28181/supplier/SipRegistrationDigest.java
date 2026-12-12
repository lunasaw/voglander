package io.github.lunasaw.voglander.intergration.wrapper.gb28181.supplier;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

import javax.sip.address.URI;
import javax.sip.header.AuthorizationHeader;
import javax.sip.message.Request;

import gov.nist.javax.sip.message.SIPRequest;

/** Validates the password proof for the REGISTER challenge emitted by gb28181-server 1.8.10. */
final class SipRegistrationDigest {
    // The pinned registrar currently emits a fixed realm and legacy MD5 without qop.
    private static final String REALM = "3402000000";
    private static final HexFormat HEX = HexFormat.of();

    private SipRegistrationDigest() {}

    static boolean matches(String deviceId, SIPRequest request, String password) {
        if (deviceId == null || deviceId.isBlank() || request == null || !Request.REGISTER.equals(request.getMethod())) {
            return false;
        }
        if (!(request.getHeader(AuthorizationHeader.NAME) instanceof AuthorizationHeader auth)
            || !"Digest".equalsIgnoreCase(auth.getScheme()) || !deviceId.equals(auth.getUsername())
            || !REALM.equals(auth.getRealm()) || !nonBlank(auth.getNonce())) {
            return false;
        }

        URI uri = auth.getURI();
        String algorithm = auth.getAlgorithm();
        String response = auth.getResponse();
        if (uri == null || !uri.equals(request.getRequestURI())
            || (algorithm != null && !"MD5".equalsIgnoreCase(algorithm))
            || response == null || response.length() != 32) {
            return false;
        }
        try {
            String ha1 = HEX.formatHex(md5(deviceId + ":" + REALM + ":" + password));
            String ha2 = HEX.formatHex(md5(Request.REGISTER + ":" + uri));
            String prefix = ha1 + ":" + auth.getNonce() + ":";
            String qop = auth.getQop();
            if (qop != null) {
                if (!"auth".equals(qop) || !nonBlank(auth.getCNonce()) || auth.getNonceCount() <= 0) {
                    return false;
                }
                prefix += String.format(Locale.ROOT, "%08x:%s:auth:", auth.getNonceCount(), auth.getCNonce());
            }
            return MessageDigest.isEqual(md5(prefix + ha2), HEX.parseHex(response));
        } catch (IllegalArgumentException malformedDigest) {
            return false;
        }
    }

    private static boolean nonBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static byte[] md5(String value) {
        try {
            return MessageDigest.getInstance("MD5").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("The configured SIP challenge algorithm is unavailable", unavailable);
        }
    }
}
