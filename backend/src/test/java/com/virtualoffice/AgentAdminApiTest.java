package com.virtualoffice;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

class AgentAdminApiTest extends IntegrationTest {
    @BeforeEach @AfterEach void reset() {
        db.sql("DELETE FROM workspace_events").update();
        db.sql("DELETE FROM connections").update();
        db.sql("DELETE FROM agents WHERE slug NOT IN ('assistant', 'coding', 'research', 'tracker')").update();
        db.sql("DELETE FROM tasks").update();
    }

    private Map<String, Object> body(String name) {
        var m = new LinkedHashMap<String, Object>();
        m.put("name", name);
        m.put("role", "Docs");
        m.put("avatar", "human");
        m.put("avatarColor", "#112233");
        m.put("systemPrompt", "Bạn là trợ lý tài liệu.");
        m.put("model", "ollama:qwen3");
        m.put("temperature", 0.3);
        m.put("deskSeat", "workspace-4");
        m.put("maxSteps", 5);
        m.put("tools", List.of(Map.of("name", "read_file")));
        return m;
    }

    private ResponseEntity<String> create(Map<String, Object> b) {
        return post("/api/agents", b, login());
    }

    private ResponseEntity<String> put(String slug, Object ifMatch, Map<String, Object> b) {
        return http().put().uri("/api/agents/" + slug).headers(h -> {
            h.setBearerAuth(login());
            h.set("If-Match", String.valueOf(ifMatch));
        }).body(b).retrieve().toEntity(String.class);
    }

    private ResponseEntity<String> delete(String slug) {
        return http().delete().uri("/api/agents/" + slug).headers(h -> h.setBearerAuth(login())).retrieve().toEntity(String.class);
    }

    private String error(ResponseEntity<String> r) {
        return JsonPath.read(r.getBody(), "$.error");
    }

    @Test void createAgentAppearsWithEvent() throws Exception {
        BlockingQueue<String> events = new LinkedBlockingQueue<>();
        WebSocketSession ws = new StandardWebSocketClient().execute(new TextWebSocketHandler() {
            @Override protected void handleTextMessage(WebSocketSession s, TextMessage m) {
                events.add(m.getPayload());
            }
        }, "ws://localhost:" + port + "/ws?token=" + login()).get(5, SECONDS);
        assertThat(JsonPath.<String>read(events.poll(5, SECONDS), "$.type")).isEqualTo("SNAPSHOT");
        var res = create(body("Trợ lý Tài liệu"));
        assertThat(res.getStatusCode().value()).isEqualTo(201);
        assertThat(JsonPath.<String>read(res.getBody(), "$.id")).isEqualTo("tro-ly-tai-lieu");
        assertThat(JsonPath.<Integer>read(res.getBody(), "$.version")).isEqualTo(1);
        assertThat(JsonPath.<Integer>read(res.getBody(), "$.maxSteps")).isEqualTo(5);
        var list = get("/api/agents", login()).getBody();
        assertThat(JsonPath.<List<String>>read(list, "$[?(@.id=='tro-ly-tai-lieu')].deskSeat")).containsExactly("workspace-4");
        assertThat(JsonPath.<List<String>>read(list, "$[?(@.id=='tro-ly-tai-lieu')].avatarColor")).containsExactly("#112233");
        var ev = events.poll(5, SECONDS);
        assertThat(JsonPath.<String>read(ev, "$.type")).isEqualTo("AGENT_CREATED");
        assertThat(JsonPath.<String>read(ev, "$.eventId")).startsWith("w");
        assertThat(JsonPath.<String>read(ev, "$.payload.agent.id")).isEqualTo("tro-ly-tai-lieu");
        assertThat(JsonPath.<Object>read(ev, "$.taskId")).isNull();
        assertThat(create(body("Trợ lý Tài liệu").entrySet().stream().filter(e -> !e.getKey().equals("deskSeat"))
                .collect(LinkedHashMap::new, (m, e) -> m.put(e.getKey(), e.getValue()), Map::putAll)).getBody())
                .contains("tro-ly-tai-lieu-2");
        ws.close();
    }

    @Test void validationNamesTheField() {
        var m = body("A");
        m.put("model", "gpt:x");
        assertThat(create(m).getStatusCode().value()).isEqualTo(400);
        assertThat(error(create(m))).contains("model");
        m = body("A");
        m.put("temperature", 1.5);
        assertThat(error(create(m))).contains("temperature");
        m = body("A");
        m.put("maxSteps", 0);
        assertThat(error(create(m))).contains("maxSteps");
        assertThat(db.sql("SELECT count(*) FROM agents WHERE slug NOT IN ('assistant', 'coding', 'research', 'tracker')").query(Long.class).single()).isZero();
    }

    @Test void webSearchNeedsAnthropic() {
        var m = body("Web");
        m.put("model", "anthropic:claude-sonnet-5-5");
        m.put("tools", List.of(Map.of("name", "web_search")));
        assertThat(create(m).getStatusCode().value()).isEqualTo(201);
        m.put("model", "ollama:qwen3");
        var res = put("web", 1, m);
        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat(error(res)).contains("web_search");
        assertThat(db.sql("SELECT model FROM agents WHERE slug = 'web'").query(String.class).single()).isEqualTo("anthropic:claude-sonnet-5-5");
        assertThat(db.sql("SELECT version FROM agents WHERE slug = 'web'").query(Integer.class).single()).isEqualTo(1);
    }

    @Test void deskSeatIsUnique() {
        var m = body("Seat");
        m.put("deskSeat", "workspace-1");
        var res = create(m);
        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat(error(res)).contains("deskSeat");
    }

    @Test void ifMatchConflict() {
        create(body("Doc"));
        var m = body("Doc");
        m.put("systemPrompt", "mới");
        var ok = put("doc", 1, m);
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<Integer>read(ok.getBody(), "$.version")).isEqualTo(2);
        var stale = put("doc", 1, m);
        assertThat(stale.getStatusCode().value()).isEqualTo(409);
        assertThat(error(stale)).isEqualTo("Agent đã được sửa ở nơi khác, tải lại");
    }

    @Test void runningTaskKeepsOldSnapshot() {
        create(body("Doc"));
        post("/api/agents/doc/tasks", Map.of("text", "go"), login());
        assertThat(postInternal("/internal/executions/claim", Map.of("workerId", "w1")).getStatusCode().value()).isEqualTo(200);
        var m = body("Doc");
        m.put("systemPrompt", "mới");
        assertThat(put("doc", 1, m).getStatusCode().value()).isEqualTo(200);
        post("/api/agents/doc/tasks", Map.of("text", "again"), login());
        var versions = db.sql("SELECT config_snapshot->>'version' FROM agent_executions e JOIN tasks t ON t.id = e.task_id ORDER BY t.created_at")
                .query(String.class).list();
        assertThat(versions).containsExactly("1", "2");
        assertThat(db.sql("SELECT config_snapshot->>'maxSteps' FROM agent_executions LIMIT 1").query(String.class).single()).isEqualTo("5");
    }

    @Test void archiveRules() {
        create(body("Doc"));
        post("/api/agents/doc/tasks", Map.of("text", "go"), login());
        postInternal("/internal/executions/claim", Map.of("workerId", "w1"));
        assertThat(delete("doc").getStatusCode().value()).isEqualTo(409);
        db.sql("UPDATE agent_executions SET status = 'completed'").update();
        assertThat(delete("doc").getStatusCode().value()).isEqualTo(204);
        assertThat(get("/api/agents", login()).getBody()).doesNotContain("\"doc\"");
        assertThat(post("/api/agents/doc/tasks", Map.of("text", "x"), login()).getStatusCode().value()).isEqualTo(404);
        assertThat(get("/api/agents/doc", login()).getStatusCode().value()).isEqualTo(404);
        assertThat(db.sql("SELECT type FROM workspace_events ORDER BY id").query(String.class).list())
                .containsExactly("AGENT_CREATED", "AGENT_DELETED");
        var again = create(body("Doc"));
        assertThat(JsonPath.<String>read(again.getBody(), "$.id")).isEqualTo("doc-2");
    }

    @Test void archiveBlockedByQueuedTask() {
        create(body("Doc"));
        post("/api/agents/doc/tasks", Map.of("text", "go"), login());
        assertThat(delete("doc").getStatusCode().value()).isEqualTo(409);
        assertThat(get("/api/agents/doc", login()).getStatusCode().value()).isEqualTo(200);
    }

    @Test void archivedAgentFreesConnection() {
        UUID ws = db.sql("SELECT id FROM workspaces ORDER BY created_at LIMIT 1").query(UUID.class).single();
        UUID c = db.sql("INSERT INTO connections (workspace_id, kind, name, credentials, tool_catalog) VALUES (?, 'github', 'c', ?, CAST(? AS jsonb)) RETURNING id")
                .params(ws, new byte[40], "[{\"name\":\"get_file_contents\",\"description\":\"r\",\"readOnly\":true}]").query(UUID.class).single();
        var m = body("Doc");
        m.put("tools", List.of(Map.of("name", "github.get_file_contents", "connection", c.toString())));
        assertThat(create(m).getStatusCode().value()).isEqualTo(201);
        assertThat(http().delete().uri("/api/connections/" + c).headers(h -> h.setBearerAuth(login())).retrieve().toEntity(String.class)
                .getStatusCode().value()).isEqualTo(409);
        assertThat(delete("doc").getStatusCode().value()).isEqualTo(204);
        assertThat(http().delete().uri("/api/connections/" + c).headers(h -> h.setBearerAuth(login())).retrieve().toEntity(String.class)
                .getStatusCode().value()).isEqualTo(204);
    }

    @Test void toolErrorsAreRoutedToToolsField() {
        var m = body("Doc");
        m.put("tools", List.of(Map.of("name", "bogus")));
        var res = create(m);
        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat(error(res)).startsWith("tools: ").contains("bogus");
    }

    @Test void deskSeatRaceIsNot500() throws Exception {
        String token = login();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(6);
        try {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
            for (int i = 0; i < 6; i++) {
                var m = body("Racer " + i);
                futures.add(pool.submit(() -> post("/api/agents", m, token).getStatusCode().value()));
            }
            var codes = new java.util.ArrayList<Integer>();
            for (var f : futures) codes.add(f.get());
            assertThat(codes).containsOnly(201, 400);
            assertThat(codes.stream().filter(c -> c == 201).count()).isEqualTo(1);
        } finally {
            pool.shutdown();
        }
    }

    @Test void delegateNeedsAnotherActiveAgent() {
        db.sql("UPDATE agents SET archived_at = now() WHERE slug IN ('assistant', 'coding', 'research', 'tracker')").update();
        try {
            var m = body("Boss");
            m.put("tools", List.of(Map.of("name", "delegate")));
            var res = create(m);
            assertThat(res.getStatusCode().value()).isEqualTo(400);
            assertThat(error(res)).startsWith("tools: ").contains("delegate");
        } finally {
            db.sql("UPDATE agents SET archived_at = NULL WHERE slug IN ('assistant', 'coding', 'research', 'tracker')").update();
        }
    }
}
