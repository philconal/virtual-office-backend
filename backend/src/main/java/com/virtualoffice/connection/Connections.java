package com.virtualoffice.connection;

import com.virtualoffice.connection.GithubGateway.ToolInfo;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class Connections {
    public record ConnectionView(UUID id, String kind, String name, Map<String, Object> meta, int toolCount,
            OffsetDateTime createdAt) { }

    public record Secret(String kind, String token) { }

    private final JdbcClient db;
    private final Crypto crypto;
    private final GithubGateway github;
    private final JsonMapper json;

    Connections(JdbcClient db, Crypto crypto, GithubGateway github, JsonMapper json) {
        this.db = db;
        this.crypto = crypto;
        this.github = github;
        this.json = json;
    }

    public UUID create(UUID workspaceId, UUID userId, String kind, String name, String token) {
        if (!"github".equals(kind)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "kind không hỗ trợ");
        String login;
        try {
            login = github.login(token);
        } catch (HttpClientErrorException.Unauthorized e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Token GitHub không hợp lệ");
        }
        var catalog = fetchCatalog(token);
        return db.sql("""
                INSERT INTO connections (workspace_id, kind, name, credentials, meta, tool_catalog, created_by)
                VALUES (:w, :k, :n, :c, CAST(:m AS jsonb), CAST(:t AS jsonb), :u) RETURNING id""")
                .param("w", workspaceId).param("k", kind).param("n", name).param("c", crypto.encrypt(token))
                .param("m", json.writeValueAsString(Map.of("login", login)))
                .param("t", json.writeValueAsString(catalog)).param("u", userId).query(UUID.class).single();
    }

    public List<ConnectionView> list(UUID workspaceId) {
        return db.sql("""
                SELECT id, kind, name, meta::text AS meta, jsonb_array_length(tool_catalog) AS tool_count, created_at
                FROM connections WHERE workspace_id = ? ORDER BY created_at, id""")
                .param(workspaceId).query((rs, i) -> new ConnectionView(rs.getObject("id", UUID.class), rs.getString("kind"),
                        rs.getString("name"), json.readValue(rs.getString("meta"), new TypeReference<Map<String, Object>>() { }),
                        rs.getInt("tool_count"), rs.getObject("created_at", OffsetDateTime.class))).list();
    }

    public void delete(UUID workspaceId, UUID id) {
        boolean used = db.sql("""
                SELECT EXISTS (SELECT 1 FROM agents WHERE workspace_id = :w
                  AND tools @> jsonb_build_array(jsonb_build_object('connection', CAST(:i AS text))))""")
                .param("w", workspaceId).param("i", id.toString()).query(Boolean.class).single();
        if (used) throw new ResponseStatusException(HttpStatus.CONFLICT, "Kết nối đang được agent sử dụng");
        if (db.sql("DELETE FROM connections WHERE id = ? AND workspace_id = ?").params(id, workspaceId).update() == 0)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Không tìm thấy kết nối");
    }

    public void refresh(UUID workspaceId, UUID id) {
        String token = crypto.decrypt(db.sql("SELECT credentials FROM connections WHERE id = ? AND workspace_id = ?")
                .params(id, workspaceId).query(byte[].class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Không tìm thấy kết nối")));
        db.sql("UPDATE connections SET tool_catalog = CAST(? AS jsonb) WHERE id = ?")
                .params(json.writeValueAsString(fetchCatalog(token)), id).update();
    }

    public List<ToolInfo> catalog(UUID workspaceId, UUID id) {
        var raw = db.sql("SELECT tool_catalog::text FROM connections WHERE id = ? AND workspace_id = ?")
                .params(id, workspaceId).query(String.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Không tìm thấy kết nối"));
        return json.readValue(raw, new TypeReference<List<ToolInfo>>() { });
    }

    public Map<UUID, Secret> secrets(Set<UUID> ids) {
        Map<UUID, Secret> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        db.sql("SELECT id, kind, credentials FROM connections WHERE id IN (:ids)").param("ids", ids)
                .query((rs, i) -> out.put(rs.getObject("id", UUID.class),
                        new Secret(rs.getString("kind"), crypto.decrypt(rs.getBytes("credentials"))))).list();
        return out;
    }

    private List<ToolInfo> fetchCatalog(String token) {
        try {
            return github.tools(token);
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Không lấy được danh sách tool GitHub");
        }
    }
}
