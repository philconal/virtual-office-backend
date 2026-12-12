package com.virtualoffice.connection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.virtualoffice.AppProperties;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class CryptoTest {
    private static Crypto crypto(int keyBytes) {
        String key = Base64.getEncoder().encodeToString(new byte[keyBytes]);
        return new Crypto(new AppProperties("x".repeat(32), "x".repeat(32), null, null, key, null, null, null));
    }

    @Test void roundTrip() {
        var c = crypto(32);
        var a = c.encrypt("ghp_x");
        assertThat(c.decrypt(a)).isEqualTo("ghp_x");
        assertThat(a).isNotEqualTo(c.encrypt("ghp_x"));
    }

    @Test void rejectsTamperedCiphertext() {
        var c = crypto(32);
        var a = c.encrypt("ghp_x");
        a[a.length - 1] ^= 1;
        assertThrows(IllegalStateException.class, () -> c.decrypt(a));
    }

    @Test void rejectsBadMasterKey() {
        assertThrows(IllegalStateException.class, () -> crypto(31));
    }
}
