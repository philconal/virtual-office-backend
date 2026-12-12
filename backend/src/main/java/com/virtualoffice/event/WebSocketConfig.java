package com.virtualoffice.event;

import com.virtualoffice.workspace.Workspaces;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

@Configuration
@EnableWebSocket
class WebSocketConfig implements WebSocketConfigurer {
    private final EventHub hub;
    private final JwtDecoder decoder;
    private final Workspaces workspaces;
    private final JdbcClient db;
    private final String[] origins;

    // cùng danh sách origin với CORS (WebConfig). Rỗng = chỉ cùng origin; client không gửi Origin (vd client Java) được tính
    // là cùng origin nên vẫn kết nối được
    WebSocketConfig(EventHub hub, JwtDecoder decoder, Workspaces workspaces, JdbcClient db,
            @Value("${app.cors-origins}") List<String> origins) {
        this.origins = origins.stream().map(String::trim).filter(o -> !o.isEmpty()).toArray(String[]::new);
        this.db = db;
        this.hub = hub;
        this.decoder = decoder;
        this.workspaces = workspaces;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(hub, "/ws").addInterceptors(new HandshakeInterceptor() {
            @Override
            public boolean beforeHandshake(ServerHttpRequest req, ServerHttpResponse res, WebSocketHandler h, Map<String, Object> attrs) {
                try {
                    String token = UriComponentsBuilder.fromUri(req.getURI()).build().getQueryParams().getFirst("token");
                    var userId = UUID.fromString(decoder.decode(token).getSubject());
                    var workspace = workspaces.select(userId, UriComponentsBuilder.fromUri(req.getURI()).build().getQueryParams().getFirst("workspace"));
                    if (workspace.isPresent()) {
                        attrs.put("workspaceId", workspace.get().id());
                        attrs.put("userId", userId);
                        db.sql("SELECT display_name, avatar_color FROM users WHERE id = ?").param(userId).query().singleRow()
                                .forEach((k, v) -> attrs.put(k.equals("display_name") ? "displayName" : "avatarColor", v));
                        return true;
                    }
                    res.setStatusCode(HttpStatus.FORBIDDEN);
                    return false;
                } catch (RuntimeException ignored) {
                }
                res.setStatusCode(HttpStatus.UNAUTHORIZED);
                return false;
            }

            @Override
            public void afterHandshake(ServerHttpRequest req, ServerHttpResponse res, WebSocketHandler h, Exception ex) { }
        }).setAllowedOrigins(origins);
    }
}
