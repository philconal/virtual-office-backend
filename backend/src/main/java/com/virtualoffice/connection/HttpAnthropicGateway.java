package com.virtualoffice.connection;

import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
class HttpAnthropicGateway implements AnthropicGateway {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final RestClient rest;

    HttpAnthropicGateway() {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(TIMEOUT).build());
        factory.setReadTimeout(TIMEOUT);
        this.rest = RestClient.builder().requestFactory(factory).build();
    }

    @Override
    public void verify(String key) {
        rest.get().uri("https://api.anthropic.com/v1/models?limit=1")
                .header("x-api-key", key).header("anthropic-version", "2023-06-01")
                .retrieve().toBodilessEntity();
    }
}
