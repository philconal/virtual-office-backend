package com.virtualoffice;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.auth.TokenService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

class WorkspaceApiTest extends IntegrationTest {
    @Autowired TokenService tokens;
    UUID ws1, memberId;
    String member;

    @BeforeEach void setUp() {
        clean();
        ws1 = db.sql("SELECT id FROM workspaces WHERE name = 'Văn phòng của tôi'").query(UUID.class).single();
        memberId = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES ('ws-b@x.com', 'x', 'b') RETURNING id")
                .query(UUID.class).single();
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'member')").params(ws1, memberId).update();
        member = tokens.issue(memberId).token();
    }

    @AfterEach void clean() {
        db.sql("DELETE FROM agent_executions").update();
        db.sql("DELETE FROM tasks").update();
        db.sql("DELETE FROM workspaces WHERE name <> 'Văn phòng của tôi'").update();
        db.sql("DELETE FROM users WHERE email = 'ws-b@x.com'").update();
    }

    private UUID createWorkspace(String name, String token) {
        var res = post("/api/workspaces", Map.of("name", name), token);
        assertThat(res.getStatusCode().value()).isEqualTo(201);
        assertThat(JsonPath.<String>read(res.getBody(), "$.role")).isEqualTo("owner");
        return UUID.fromString(JsonPath.read(res.getBody(), "$.id"));
    }

    @Test void createWorkspaceSeedsAgentsAndLists() {
        UUID ws2 = createWorkspace("Second", login());
        assertThat(db.sql("SELECT count(*) FROM agents WHERE workspace_id = ?").param(ws2).query(Long.class).single()).isEqualTo(4);
        var list = get("/api/workspaces", login());
        assertThat(JsonPath.<List<String>>read(list.getBody(), "$[*].name")).containsExactly("Văn phòng của tôi", "Second");
        assertThat(JsonPath.<List<String>>read(list.getBody(), "$[*].role")).containsExactly("owner", "owner");
        var me = get("/api/me", login());
        assertThat(JsonPath.<List<String>>read(me.getBody(), "$.workspaces[*].id")).containsExactly(ws1.toString(), ws2.toString());
        assertThat(JsonPath.<String>read(me.getBody(), "$.workspace.id")).isEqualTo(ws1.toString());
        var meWs2 = exchange(HttpMethod.GET, "/api/me", null, login(), ws2);
        assertThat(JsonPath.<String>read(meWs2.getBody(), "$.workspace.id")).isEqualTo(ws2.toString());
        assertThat(post("/api/workspaces", Map.of("name", " "), login()).getStatusCode().value()).isEqualTo(400);
    }

    @Test void seededAgentsPassTheirOwnValidation() {
        String token = login();
        UUID ws2 = createWorkspace("Second", token);
        for (String slug : List.of("assistant", "coding", "research")) {
            var detail = exchange(HttpMethod.GET, "/api/agents/" + slug, null, token, ws2);
            Map<String, Object> body = new java.util.HashMap<>(JsonPath.read(detail.getBody(), "$"));
            Object version = body.remove("version");
            body.remove("id");
            var put = http().put().uri("/api/agents/" + slug).headers(h -> {
                h.setBearerAuth(token);
                h.set("X-Workspace-Id", ws2.toString());
                h.set("If-Match", version.toString());
            }).body(body).retrieve().toEntity(String.class);
            assertThat(put.getStatusCode().value()).as(slug + " " + put.getBody()).isEqualTo(200);
        }
    }

    @Test void workspaceHeaderSelects() {
        UUID ws2 = createWorkspace("Second", login());
        var agents = exchange(HttpMethod.GET, "/api/agents", null, login(), ws2);
        assertThat(JsonPath.<List<String>>read(agents.getBody(), "$[*].id")).containsExactlyInAnyOrder("assistant", "coding", "research", "tracker");
        post("/api/agents/coding/tasks", Map.of("text", "in ws1"), login());
        var other = exchange(HttpMethod.GET, "/api/tasks", null, login(), ws2);
        assertThat(JsonPath.<List<String>>read(other.getBody(), "$[*].id")).isEmpty();
        assertThat(JsonPath.<List<String>>read(get("/api/tasks", login()).getBody(), "$[*].id")).hasSize(1);
        var byParam = get("/api/tasks?workspace=" + ws2, login());
        assertThat(JsonPath.<List<String>>read(byParam.getBody(), "$[*].id")).isEmpty();
    }

    @Test void notMemberOfWorkspaceIs403() {
        UUID ws2 = createWorkspace("Second", login());
        for (Object header : List.of(ws2, "not-a-uuid")) {
            var res = exchange(HttpMethod.GET, "/api/agents", null, member, header);
            assertThat(res.getStatusCode().value()).isEqualTo(403);
            assertThat(JsonPath.<String>read(res.getBody(), "$.error")).isEqualTo("Bạn không có quyền thực hiện thao tác này");
        }
        assertThat(exchange(HttpMethod.GET, "/api/agents", null, member, ws1).getStatusCode().value()).isEqualTo(200);
    }

    @Test void memberCanCreateOwnWorkspaceAndIsItsOwner() {
        UUID mine = createWorkspace("Mine", member);
        assertThat(exchange(HttpMethod.PUT, "/api/agents/coding/tools", List.of(), member, mine).getStatusCode().value()).isEqualTo(200);
        assertThat(exchange(HttpMethod.PUT, "/api/agents/coding/tools", List.of(), member, ws1).getStatusCode().value()).isEqualTo(403);
        assertThat(exchange(HttpMethod.GET, "/api/agents", null, login(), mine).getStatusCode().value()).isEqualTo(403);
    }

    private CountDownLatch connect(String token, UUID workspace) throws Exception {
        var closed = new CountDownLatch(1);
        new StandardWebSocketClient().execute(new TextWebSocketHandler() {
            @Override public void afterConnectionClosed(WebSocketSession s, CloseStatus status) {
                closed.countDown();
            }
        }, "ws://localhost:" + port + "/ws?token=" + token + (workspace == null ? "" : "&workspace=" + workspace)).get(5, SECONDS);
        return closed;
    }

    @Test void webSocketHonoursWorkspaceParam() throws Exception {
        UUID ws2 = createWorkspace("Second", login());
        assertThat(connect(member, ws1)).isNotNull();
        assertThatThrownBy(() -> connect(member, ws2)).isInstanceOf(ExecutionException.class);
        assertThat(connect(login(), ws2)).isNotNull();
    }

    @Test void removedMemberLosesAccess() throws Exception {
        var closed = connect(member, ws1);
        assertThat(exchange(HttpMethod.GET, "/api/agents", null, member, ws1).getStatusCode().value()).isEqualTo(200);
        assertThat(exchange(HttpMethod.DELETE, "/api/members/" + memberId, null, login(), null).getStatusCode().value()).isEqualTo(204);
        assertThat(exchange(HttpMethod.GET, "/api/agents", null, member, ws1).getStatusCode().value()).isEqualTo(403);
        assertThat(exchange(HttpMethod.GET, "/api/agents", null, member, null).getStatusCode().value()).isEqualTo(403);
        assertThat(closed.await(5, SECONDS)).isTrue();
    }

    @Test void removedMemberKeepsOtherWorkspaceSessions() throws Exception {
        UUID mine = createWorkspace("Mine", member);
        var other = connect(member, mine);
        var removed = connect(member, ws1);
        exchange(HttpMethod.DELETE, "/api/members/" + memberId, null, login(), null);
        assertThat(removed.await(5, SECONDS)).isTrue();
        assertThat(other.await(1, SECONDS)).isFalse();
    }
}
