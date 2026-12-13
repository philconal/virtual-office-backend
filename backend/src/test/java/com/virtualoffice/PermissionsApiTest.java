package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.auth.TokenService;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

class PermissionsApiTest extends IntegrationTest {
    static final String DENIED = "Bạn không có quyền thực hiện thao tác này";

    @Autowired TokenService tokens;
    String member;
    UUID memberId;

    @BeforeEach void setUp() {
        clean();
        memberId = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES ('perm-b@x.com', 'x', 'b') RETURNING id")
                .query(UUID.class).single();
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) SELECT workspace_id, ?, 'member' FROM workspace_members LIMIT 1")
                .param(memberId).update();
        member = tokens.issue(memberId).token();
    }

    @AfterEach void clean() {
        db.sql("DELETE FROM agent_approvals").update();
        db.sql("DELETE FROM execution_events").update();
        db.sql("DELETE FROM agent_executions").update();
        db.sql("DELETE FROM tasks").update();
        db.sql("DELETE FROM users WHERE email = 'perm-b@x.com'").update();
    }

    private void assertDenied(ResponseEntity<String> res) {
        assertThat(res.getStatusCode().value()).isEqualTo(403);
        assertThat(JsonPath.<String>read(res.getBody(), "$.error")).isEqualTo(DENIED);
    }

    private UUID task(String agent, String token) {
        return UUID.fromString(JsonPath.read(post("/api/agents/" + agent + "/tasks", Map.of("text", "go"), token).getBody(), "$.taskId"));
    }

    private UUID claim(String worker) {
        return UUID.fromString(JsonPath.read(postInternal("/internal/executions/claim", Map.of("workerId", worker)).getBody(), "$.executionId"));
    }

    private UUID approval(UUID exec, String worker) {
        return UUID.fromString(JsonPath.read(postInternal("/internal/executions/" + exec + "/approvals",
                Map.of("workerId", worker, "tool", "github.x", "args", Map.of())).getBody(), "$.approvalId"));
    }

    private ResponseEntity<String> decide(UUID approval, String token) {
        return post("/api/approvals/" + approval, Map.of("decision", "approve"), token);
    }

    @Test void memberCannotEditAgents() {
        var agent = Map.of("name", "X", "role", "r", "systemPrompt", "p", "model", "ollama:qwen3");
        assertDenied(exchange(HttpMethod.PUT, "/api/agents/coding", agent, member, null));
        assertDenied(post("/api/agents", agent, member));
        assertDenied(exchange(HttpMethod.DELETE, "/api/agents/coding", null, member, null));
        assertDenied(exchange(HttpMethod.PUT, "/api/agents/coding/tools", java.util.List.of(), member, null));
        assertThat(exchange(HttpMethod.PUT, "/api/agents/coding/tools", java.util.List.of(), login(), null).getStatusCode().value()).isEqualTo(200);
        assertThat(get("/api/agents", member).getStatusCode().value()).isEqualTo(200);
        assertThat(get("/api/agents/coding", member).getStatusCode().value()).isEqualTo(200);
    }

    @Test void memberCannotManageConnections() {
        assertDenied(post("/api/connections", Map.of("kind", "github", "name", "n", "token", "t"), member));
        assertDenied(exchange(HttpMethod.DELETE, "/api/connections/" + UUID.randomUUID(), null, member, null));
        assertDenied(post("/api/connections/" + UUID.randomUUID() + "/refresh", Map.of(), member));
    }

    @Test void memberCannotLinkTelegram() {
        assertDenied(post("/api/telegram/link-code", Map.of(), member));
        assertDenied(get("/api/telegram/link", member));
        assertDenied(exchange(HttpMethod.DELETE, "/api/telegram/link", null, member, null));
    }

    @Test void memberDecidesOnlyOwnApprovals() {
        task("assistant", login());
        UUID ownerExec = claim("w1");
        UUID ownerApproval = approval(ownerExec, "w1");
        assertDenied(decide(ownerApproval, member));

        UUID parent = task("coding", member);
        UUID parentExec = claim("w2");
        UUID child = UUID.fromString(JsonPath.read(postInternal("/internal/tasks",
                Map.of("workerId", "w2", "parentExecutionId", parentExec, "agentId", "research", "text", "sub")).getBody(), "$.taskId"));
        UUID childExec = claim("w3");
        UUID childApproval = approval(childExec, "w3");
        assertThat(decide(childApproval, member).getStatusCode().value()).isEqualTo(200);
        assertThat(db.sql("SELECT status FROM agent_approvals WHERE id = ?").param(ownerApproval).query(String.class).single()).isEqualTo("pending");
        assertThat(decide(ownerApproval, login()).getStatusCode().value()).isEqualTo(200);
        assertThat(child).isNotEqualTo(parent);
    }

    @Test void memberCancelsOnlyOwnTasks() {
        UUID ownerTask = task("coding", login());
        assertDenied(post("/api/tasks/" + ownerTask + "/cancel", Map.of(), member));
        UUID own = task("research", member);
        assertThat(post("/api/tasks/" + own + "/cancel", Map.of(), member).getStatusCode().value()).isEqualTo(200);
        UUID another = task("research", member);
        assertThat(post("/api/tasks/" + another + "/cancel", Map.of(), login()).getStatusCode().value()).isEqualTo(200);
        assertThat(post("/api/tasks/" + ownerTask + "/cancel", Map.of(), login()).getStatusCode().value()).isEqualTo(200);
    }

    @Test void memberManagementIsOwnerOnly() {
        assertDenied(get("/api/members", member));
        assertDenied(exchange(HttpMethod.PATCH, "/api/members/" + memberId, Map.of("role", "owner"), member, null));
        assertDenied(exchange(HttpMethod.DELETE, "/api/members/" + memberId, null, member, null));
    }
}
