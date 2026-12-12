package com.virtualoffice.agent;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import org.junit.jupiter.api.Test;

class SlugsTest {
    @Test void slugFromVietnameseName() {
        assertThat(Slugs.of("Trợ lý Tài liệu", Set.of())).isEqualTo("tro-ly-tai-lieu");
        assertThat(Slugs.of("Trợ lý Tài liệu", Set.of("tro-ly-tai-lieu"))).isEqualTo("tro-ly-tai-lieu-2");
        assertThat(Slugs.of("Trợ lý Tài liệu", Set.of("tro-ly-tai-lieu", "tro-ly-tai-lieu-2"))).isEqualTo("tro-ly-tai-lieu-3");
        assertThat(Slugs.of("Đ", Set.of())).isEqualTo("d");
        assertThat(Slugs.of("  !!  ", Set.of())).isEqualTo("agent");
    }
}
