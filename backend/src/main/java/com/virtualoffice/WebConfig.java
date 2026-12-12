package com.virtualoffice;

import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
class WebConfig implements WebMvcConfigurer {
    private final String kitDir;

    WebConfig(@Value("${app.kit-dir}") String kitDir) {
        this.kitDir = kitDir;
    }

    // Web chạy ở origin khác (VITE_API_URL). Xác thực bằng Bearer và ?token= trên WebSocket, không có cookie, nên không
    // bật allowCredentials. Rỗng = chỉ cùng origin: preflight từ origin lạ bị 403.
    @Bean
    CorsConfigurationSource corsConfigurationSource(@Value("${app.cors-origins}") List<String> origins) {
        var c = new CorsConfiguration();
        c.setAllowedOrigins(origins.stream().map(String::trim).filter(o -> !o.isEmpty()).toList());
        c.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE"));
        c.setAllowedHeaders(List.of("Authorization", "Content-Type", "If-Match", "X-Workspace-Id"));
        c.setMaxAge(Duration.ofHours(1));
        var source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", c);
        return source;
    }

    // kit 3D (image chép từ ghcr.io/philconal/vo-kit lúc build); tên file không có hash nên không đặt immutable
    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/kit/**").addResourceLocations("file:" + kitDir + "/")
                .setCacheControl(CacheControl.maxAge(Duration.ofMinutes(5)));
    }
}
