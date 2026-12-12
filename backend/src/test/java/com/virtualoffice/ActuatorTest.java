package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class ActuatorTest extends IntegrationTest {
    @Test void healthIsPublicAndShowsDb() {
        var res = get("/actuator/health", null);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(JsonPath.<String>read(res.getBody(), "$.status")).isEqualTo("UP");
        assertThat(JsonPath.<String>read(res.getBody(), "$.components.db.status")).isEqualTo("UP");
    }

    @Test void metricsAreExposedInternally() {
        assertThat(get("/actuator/metrics", null).getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
