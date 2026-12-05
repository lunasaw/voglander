package io.github.lunasaw.voglander.web.api.onvif;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Authenticated encryption using a dedicated externally managed deployment key. */
final class OnvifCredentialCipher {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final SecretKeySpec key;

    OnvifCredentialCipher(String encoded) {
        byte[] bytes = Base64.getDecoder().decode(encoded.strip());
        if (bytes.length != 32) throw new IllegalArgumentException("ONVIF credential key must be 32 bytes");
        key = new SecretKeySpec(bytes, "AES");
        Arrays.fill(bytes, (byte) 0);
    }

    String encrypt(String context, String plaintext) throws GeneralSecurityException {
        byte[] nonce = new byte[12];
        RANDOM.nextBytes(nonce);
        byte[] body = cipher(Cipher.ENCRYPT_MODE, nonce, context).doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        byte[] sealed = Arrays.copyOf(nonce, nonce.length + body.length);
        System.arraycopy(body, 0, sealed, nonce.length, body.length);
        return Base64.getEncoder().encodeToString(sealed);
    }

    String decrypt(String context, String encoded) throws GeneralSecurityException {
        byte[] sealed = Base64.getDecoder().decode(encoded);
        if (sealed.length < 28) throw new GeneralSecurityException("Invalid ciphertext");
        return new String(cipher(Cipher.DECRYPT_MODE, Arrays.copyOf(sealed, 12), context)
            .doFinal(sealed, 12, sealed.length - 12), StandardCharsets.UTF_8);
    }

    private Cipher cipher(int mode, byte[] nonce, String context) throws GeneralSecurityException {
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, nonce));
        cipher.updateAAD(("voglander/onvif/v1/" + context).getBytes(StandardCharsets.UTF_8));
        return cipher;
    }
}
