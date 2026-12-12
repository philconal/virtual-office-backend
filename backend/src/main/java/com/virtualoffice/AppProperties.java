package com.virtualoffice;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(String jwtSecret, String internalToken, String adminEmail, String adminPassword,
        String masterKey, String githubApiUrl, String githubMcpUrl, List<String> trustedProxies) {
    public AppProperties {
        trustedProxies = trustedProxies == null ? List.of() : List.copyOf(trustedProxies);
        if (jwtSecret == null || jwtSecret.getBytes(StandardCharsets.UTF_8).length < 32)
            throw new IllegalStateException("JWT_SECRET must be at least 32 bytes");
        if (internalToken == null || internalToken.length() < 32)
            throw new IllegalStateException("INTERNAL_TOKEN must be at least 32 characters");
        if (githubApiUrl == null) githubApiUrl = "https://api.github.com";
        if (githubMcpUrl == null) githubMcpUrl = "https://api.githubcopilot.com/mcp/";
    }
}
