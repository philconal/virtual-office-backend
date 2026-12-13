package com.virtualoffice.connection;

import com.virtualoffice.connection.GithubGateway.ToolInfo;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class Connections {
    public record ConnectionView(UUID id, String kind, String name, Map<String, Object> meta, int toolCount,
            OffsetDateTime createdAt) { }

    public record Secret(String kind, String token) {
        @Override
        public String toString() {
            return "Secret[kind=" + kind + ", token=***]";
        }
    }

    private static final Logger log = LoggerFactory.getLogger(Connections.class);

    private final JdbcClient db;
    private final Crypto crypto;
    private final GithubGateway github;
    private final AnthropicGateway anthropic;
    private final MicrosoftGateway microsoft;
    private final TelegramClient telegram;
    private final JsonMapper json;
    private final boolean peopleFake;

    Connections(JdbcClient db, Crypto crypto, GithubGateway github, AnthropicGateway anthropic, MicrosoftGateway microsoft,
            TelegramClient telegram, JsonMapper json, @Value("${app.people-fake:false}") boolean peopleFake) {
        this.peopleFake = peopleFake;
        this.db = db;
        this.telegram = telegram;
        this.crypto = crypto;
        this.github = github;
        this.anthropic = anthropic;
        this.microsoft = microsoft;
        this.json = json;
    }

    public UUID createMicrosoft(UUID workspaceId, UUID userId, String name, String tenantId, String clientId, String secret) {
        if (tenantId == null || tenantId.isBlank() || clientId == null || clientId.isBlank())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Cần tenant id và client id");
        var app = new MicrosoftGateway.App(tenantId.strip(), clientId.strip(), secret);
        try {
            microsoft.verify(app);
        } catch (HttpClientErrorException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Tenant, client id hoặc client secret Microsoft không hợp lệ");
        } catch (RuntimeException e) {
            throw badGateway(e, "Không kiểm tra được ứng dụng Microsoft");
        }
        return db.sql("""
                INSERT INTO connections (workspace_id, kind, name, credentials, meta, created_by)
                VALUES (:w, 'microsoft', :n, :c, CAST(:m AS jsonb), :u) RETURNING id""")
                .param("w", workspaceId).param("n", name)
                .param("c", crypto.encrypt(json.writeValueAsString(Map.of("tenantId", app.tenantId(),
                        "clientId", app.clientId(), "clientSecret", secret))))
                .param("m", json.writeValueAsString(Map.of("tenantId", app.tenantId(), "clientId", app.clientId())))
                .param("u", userId).query(UUID.class).single();
    }

    public UUID createFakeMicrosoft(UUID workspaceId, UUID userId, String name) {
        if (!peopleFake) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Provider Microsoft giả chỉ bật ở môi trường dev");
        return db.sql("""
                INSERT INTO connections (workspace_id, kind, name, credentials, meta, created_by)
                VALUES (:w, 'microsoft', :n, :c, CAST('{"fake": true}' AS jsonb), :u) RETURNING id""")
                .param("w", workspaceId).param("n", name)
                .param("c", crypto.encrypt(json.writeValueAsString(new MicrosoftGateway.App("fake", "fake", "", true))))
                .param("u", userId).query(UUID.class).single();
    }

    public Optional<MicrosoftGateway.App> microsoftApp(UUID workspaceId, UUID connectionId) {
        return db.sql("SELECT credentials FROM connections WHERE id = ? AND workspace_id = ? AND kind = 'microsoft'")
                .params(connectionId, workspaceId).query(byte[].class).optional()
                .map(c -> json.readValue(crypto.decrypt(c), MicrosoftGateway.App.class));
    }

    public UUID create(UUID workspaceId, UUID userId, String kind, String name, String token) {
        if ("anthropic".equals(kind)) return createAnthropic(workspaceId, userId, name, token);
        if ("telegram".equals(kind)) return createTelegram(workspaceId, userId, name, token);
        if (!"github".equals(kind)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "kind không hỗ trợ");
        String login;
        try {
            login = github.login(token);
        } catch (HttpClientErrorException.Unauthorized e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Token GitHub không hợp lệ");
        } catch (RuntimeException e) {
            throw badGateway(e, "Không lấy được thông tin GitHub");
        }
        if (login == null || login.isBlank()) throw badGateway(null, "Không lấy được thông tin GitHub");
        var catalog = fetchCatalog(token);
        return db.sql("""
                INSERT INTO connections (workspace_id, kind, name, credentials, meta, tool_catalog, created_by)
                VALUES (:w, :k, :n, :c, CAST(:m AS jsonb), CAST(:t AS jsonb), :u) RETURNING id""")
                .param("w", workspaceId).param("k", kind).param("n", name).param("c", crypto.encrypt(token))
                .param("m", json.writeValueAsString(Map.of("login", login)))
                .param("t", json.writeValueAsString(catalog)).param("u", userId).query(UUID.class).single();
    }

    private UUID createAnthropic(UUID workspaceId, UUID userId, String name, String token) {
        try {
            anthropic.verify(token);
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "API key Anthropic không hợp lệ");
        } catch (RuntimeException e) {
            throw badGateway(e, "Không kiểm tra được API key Anthropic");
        }
        return db.sql("INSERT INTO connections (workspace_id, kind, name, credentials, created_by) VALUES (?, 'anthropic', ?, ?, ?) RETURNING id")
                .params(workspaceId, name, crypto.encrypt(token), userId).query(UUID.class).single();
    }

    /** Bot Telegram của workspace (FR-9.1): kiểm token bằng getMe, lưu username để web chỉ owner tới đúng bot. */
    private UUID createTelegram(UUID workspaceId, UUID userId, String name, String token) {
        if (!TelegramClient.validToken(token)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Token Telegram không hợp lệ");
        if (db.sql("SELECT EXISTS (SELECT 1 FROM connections WHERE workspace_id = ? AND kind = 'telegram')").param(workspaceId)
                .query(Boolean.class).single()) throw telegramExists();
        Map<?, ?> me;
        try {
            me = (Map<?, ?>) telegram.call(token, "getMe", Map.of());
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.NotFound e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Token Telegram không hợp lệ");
        } catch (RuntimeException e) {
            throw badGateway(e, "Không kiểm tra được bot Telegram");
        }
        if (me == null || !(me.get("username") instanceof String username)) throw badGateway(null, "Không kiểm tra được bot Telegram");
        try {
            return db.sql("""
                    INSERT INTO connections (workspace_id, kind, name, credentials, meta, created_by)
                    VALUES (?, 'telegram', ?, ?, CAST(? AS jsonb), ?) RETURNING id""")
                    .params(workspaceId, name, crypto.encrypt(token), json.writeValueAsString(Map.of("username", username)), userId)
                    .query(UUID.class).single();
        } catch (DuplicateKeyException e) {
            throw telegramExists();
        }
    }

    private static ResponseStatusException telegramExists() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Workspace đã có bot Telegram");
    }

    public Optional<Secret> anthropicKey(UUID workspaceId) {
        return db.sql("SELECT credentials FROM connections WHERE workspace_id = ? AND kind = 'anthropic' ORDER BY created_at DESC, id LIMIT 1")
                .param(workspaceId).query(byte[].class).optional().map(c -> new Secret("anthropic", crypto.decrypt(c)));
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
        int n = db.sql("""
                DELETE FROM connections c WHERE c.id = :i AND c.workspace_id = :w
                  AND NOT EXISTS (SELECT 1 FROM agents a WHERE a.workspace_id = c.workspace_id AND a.archived_at IS NULL
                    AND a.tools @> jsonb_build_array(jsonb_build_object('connection', CAST(:i AS text))))""")
                .param("i", id).param("w", workspaceId).update();
        if (n > 0) return;
        boolean exists = db.sql("SELECT EXISTS (SELECT 1 FROM connections WHERE id = ? AND workspace_id = ?)")
                .params(id, workspaceId).query(Boolean.class).single();
        throw exists ? new ResponseStatusException(HttpStatus.CONFLICT, "Kết nối đang được agent sử dụng")
                : new ResponseStatusException(HttpStatus.NOT_FOUND, "Không tìm thấy kết nối");
    }

    public void refresh(UUID workspaceId, UUID id) {
        var secret = secrets(workspaceId, Set.of(id)).get(id);
        if (secret == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Không tìm thấy kết nối");
        if (!secret.kind().equals("github")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Chỉ làm mới được kết nối GitHub");
        String token = secret.token();
        db.sql("UPDATE connections SET tool_catalog = CAST(? AS jsonb) WHERE id = ?")
                .params(json.writeValueAsString(fetchCatalog(token)), id).update();
    }

    public List<ToolInfo> catalog(UUID workspaceId, UUID id) {
        var raw = db.sql("SELECT tool_catalog::text FROM connections WHERE id = ? AND workspace_id = ?")
                .params(id, workspaceId).query(String.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Không tìm thấy kết nối"));
        return json.readValue(raw, new TypeReference<List<ToolInfo>>() { });
    }

    public Map<UUID, Secret> secrets(UUID workspaceId, Set<UUID> ids) {
        Map<UUID, Secret> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        db.sql("SELECT id, kind, credentials FROM connections WHERE workspace_id = :w AND id IN (:ids)")
                .param("w", workspaceId).param("ids", ids)
                .query((rs, i) -> out.put(rs.getObject("id", UUID.class),
                        new Secret(rs.getString("kind"), crypto.decrypt(rs.getBytes("credentials"))))).list();
        return out;
    }

    private List<ToolInfo> fetchCatalog(String token) {
        try {
            return github.tools(token);
        } catch (RuntimeException e) {
            throw badGateway(e, "Không lấy được danh sách tool GitHub");
        }
    }

    private static ResponseStatusException badGateway(RuntimeException e, String message) {
        if (e != null)
            log.warn("Upstream call failed: {}{}", e.getClass().getSimpleName(),
                    e instanceof RestClientResponseException r ? " status=" + r.getStatusCode().value() : "");
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, message);
    }
}
