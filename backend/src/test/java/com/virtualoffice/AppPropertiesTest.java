package com.virtualoffice;

import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class AppPropertiesTest {
    @Test void rejectsShortJwtSecret() {
        assertThrows(IllegalStateException.class, () -> new AppProperties("short", "x".repeat(32), null, null, null, null, null, null));
    }

    @Test void rejectsShortInternalToken() {
        assertThrows(IllegalStateException.class, () -> new AppProperties("x".repeat(32), "short", null, null, null, null, null, null));
    }
}
