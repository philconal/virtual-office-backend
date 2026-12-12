package com.virtualoffice.connection;

import com.virtualoffice.AppProperties;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

@Component
public class Crypto {
    private static final int IV = 12;

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    Crypto(AppProperties props) {
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(props.masterKey());
        } catch (RuntimeException e) {
            throw new IllegalStateException("MASTER_KEY must be base64 of exactly 32 bytes");
        }
        if (raw.length != 32) throw new IllegalStateException("MASTER_KEY must be base64 of exactly 32 bytes");
        key = new SecretKeySpec(raw, "AES");
    }

    public byte[] encrypt(String plain) {
        try {
            byte[] iv = new byte[IV];
            random.nextBytes(iv);
            var c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = Arrays.copyOf(iv, IV + ct.length);
            System.arraycopy(ct, 0, out, IV, ct.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("cannot encrypt", e);
        }
    }

    public String decrypt(byte[] data) {
        try {
            var c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, data, 0, IV));
            return new String(c.doFinal(data, IV, data.length - IV), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IllegalStateException("cannot decrypt connection");
        }
    }
}
