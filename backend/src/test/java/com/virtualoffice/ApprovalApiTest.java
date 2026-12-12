package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.auth.TokenService;
import com.virtualoffice.execution.ExecutionQueue;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;

class ApprovalApiTest extends IntegrationTest {
    @Autowired ExecutionQueue queue;
    @Autowired TokenService tokens;

    @BeforeEach @AfterEach void clean() {
        db.sql("DELETE FROM agent_approvals").update();
        db.sql("DELETE FROM execution_events").update();
        db.sql("DELETE FROM agent_executions").update();
        db.sql("DELETE FROM tasks").update();
    }

    private ResponseEntity<String> claim(String agent, String worker) {
        post("/api/agents/" + agent + "/tasks", Map.of("text", "go"), login());
        return postInternal("/internal/executions/claim", Map.of("workerId", worker));
    }

    private UUID claimed(String agent, String worker) {
        return UUID.fromString(JsonPath.read(claim(agent, worker).getBody(), "$.executionId"));
    }

    private ResponseEntity<String> request(UUID exec, String worker, Map<String, Object> args) {
        return postInternal("/internal/executions/" + exec + "/approvals",
                Map.of("workerId", worker, "tool", "github.create_pull_request_review", "args", args));
    }

    private UUID requested(UUID exec) {
        return UUID.fromString(JsonPath.read(request(exec, "w1", Map.of("body", "ok")).getBody(), "$.approvalId"));
    }

    private ResponseEntity<String> decide(UUID approval, String decision, String reason, String token) {
        var body = reason == null ? Map.of("decision", decision) : Map.of("decision", decision, "reason", reason);
        return post("/api/approvals/" + approval, body, token);
    }

    private String status(UUID exec) {
        return db.sql("SELECT status FROM agent_executions WHERE id = ?").param(exec).query(String.class).single();
    }

    private List<String> eventTypes(UUID exec) {
        return db.sql("SELECT type FROM execution_events WHERE execution_id = ? ORDER BY id").param(exec).query(String.class).list();
    }

    private String payload(UUID exec, String type) {
        return db.sql("SELECT payload::text FROM execution_events WHERE execution_id = ? AND type = ? ORDER BY id DESC LIMIT 1")
                .params(exec, type).query(String.class).single();
    }

    @Test void requestPausesExecution() {
        UUID exec = claimed("research", "w1");
        assertThat(request(exec, "w2", Map.of()).getStatusCode().value()).isEqualTo(409);
        var res = request(exec, "w1", Map.of("body", "ok"));
        assertThat(res.getStatusCode().value()).isEqualTo(201);
        UUID approval = UUID.fromString(JsonPath.read(res.getBody(), "$.approvalId"));
        assertThat(status(exec)).isEqualTo("waiting_approval");
        assertThat(db.sql("SELECT worker_id FROM agent_executions WHERE id = ?").param(exec).query(String.class).optional()).isEmpty();
        assertThat(eventTypes(exec)).containsExactly("AGENT_STATUS_CHANGED", "TASK_STARTED", "APPROVAL_REQUESTED", "AGENT_STATUS_CHANGED");
        var requested = payload(exec, "APPROVAL_REQUESTED");
        assertThat(JsonPath.<String>read(requested, "$.approvalId")).isEqualTo(approval.toString());
        assertThat(JsonPath.<String>read(requested, "$.tool")).isEqualTo("github.create_pull_request_review");
        assertThat(JsonPath.<String>read(requested, "$.args.body")).isEqualTo("ok");
        assertThat(JsonPath.<String>read(requested, "$.argsPreview")).isEqualTo("{\"body\":\"ok\"}");
        assertThat(JsonPath.<String>read(payload(exec, "AGENT_STATUS_CHANGED"), "$.status")).isEqualTo("waiting");
        assertThat(db.sql("SELECT attempts FROM agent_executions WHERE id = ?").param(exec).query(Integer.class).single()).isEqualTo(0);
        assertThat(JsonPath.<List<String>>read(get("/api/agents", login()).getBody(), "$[?(@.id=='research')].status")).containsExactly("waiting");
    }

    @Test void agentStaysBusyWhileWaiting() {
        UUID exec = claimed("research", "w1");
        requested(exec);
        assertThat(claim("research", "w2").getStatusCode().value()).isEqualTo(204);
        assertThat(claim("coding", "w2").getStatusCode().value()).isEqualTo(200);
    }

    @Test void sweeperIgnoresWaiting() {
        UUID exec = claimed("research", "w1");
        requested(exec);
        db.sql("UPDATE agent_executions SET claimed_at = now() - interval '1 hour' WHERE id = ?").param(exec).update();
        queue.sweepExpiredLeases();
        assertThat(status(exec)).isEqualTo("waiting_approval");
    }

    @Test void approveRequeuesWithResume() {
        UUID exec = claimed("research", "w1");
        UUID task = db.sql("SELECT task_id FROM agent_executions WHERE id = ?").param(exec).query(UUID.class).single();
        UUID approval = requested(exec);
        assertThat(decide(approval, "approve", null, login()).getStatusCode().value()).isEqualTo(200);
        assertThat(status(exec)).isEqualTo("queued");
        assertThat(JsonPath.<String>read(payload(exec, "APPROVAL_DECIDED"), "$.decision")).isEqualTo("approve");
        assertThat(JsonPath.<String>read(payload(exec, "APPROVAL_DECIDED"), "$.approvalId")).isEqualTo(approval.toString());
        var again = postInternal("/internal/executions/claim", Map.of("workerId", "w2"));
        assertThat(again.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<String>read(again.getBody(), "$.taskId")).isEqualTo(task.toString());
        assertThat(JsonPath.<String>read(again.getBody(), "$.resume.approvalId")).isEqualTo(approval.toString());
        assertThat(JsonPath.<String>read(again.getBody(), "$.resume.decision")).isEqualTo("approve");
        assertThat(JsonPath.<Object>read(again.getBody(), "$.resume.reason")).isNull();
        assertThat(eventTypes(exec).stream().filter(t -> t.equals("TASK_STARTED")).count()).isEqualTo(1);
        assertThat(eventTypes(exec)).endsWith("APPROVAL_DECIDED", "AGENT_STATUS_CHANGED");
    }

    @Test void secondDecisionIs409() {
        UUID approval = requested(claimed("research", "w1"));
        assertThat(decide(approval, "approve", null, login()).getStatusCode().value()).isEqualTo(200);
        assertThat(decide(approval, "approve", null, login()).getStatusCode().value()).isEqualTo(409);
        assertThat(decide(approval, "reject", "x", login()).getStatusCode().value()).isEqualTo(409);
        assertThat(db.sql("SELECT count(*) FROM execution_events WHERE type = 'APPROVAL_DECIDED'").query(Integer.class).single()).isEqualTo(1);
    }

    @Test void rejectCarriesReason() {
        UUID approval = requested(claimed("research", "w1"));
        assertThat(decide(approval, "reject", "không phải repo này", login()).getStatusCode().value()).isEqualTo(200);
        var res = postInternal("/internal/executions/claim", Map.of("workerId", "w2"));
        assertThat(JsonPath.<String>read(res.getBody(), "$.resume.decision")).isEqualTo("reject");
        assertThat(JsonPath.<String>read(res.getBody(), "$.resume.reason")).isEqualTo("không phải repo này");
    }

    @Test void invalidDecisionIs400() {
        UUID approval = requested(claimed("research", "w1"));
        assertThat(decide(approval, "maybe", null, login()).getStatusCode().value()).isEqualTo(400);
    }

    @Test void pendingListTruncatesArgs() {
        UUID exec = claimed("research", "w1");
        var res = request(exec, "w1", Map.of("diff", "x".repeat(1_000_000)));
        assertThat(res.getStatusCode().value()).isEqualTo(201);
        var body = get("/api/approvals?status=pending", login()).getBody();
        assertThat(JsonPath.<String>read(body, "$[0].argsPreview").length()).isLessThanOrEqualTo(2000);
        assertThat(JsonPath.<String>read(body, "$[0].agentId")).isEqualTo("research");
        assertThat(JsonPath.<String>read(body, "$[0].tool")).isEqualTo("github.create_pull_request_review");
        assertThat(JsonPath.<Object>read(body, "$[0].args")).isNull();
        assertThat(body.length()).isLessThan(10_000);
        assertThat(db.sql("SELECT length(args->>'diff') FROM agent_approvals").query(Integer.class).single()).isEqualTo(1_000_000);
        var event = payload(exec, "APPROVAL_REQUESTED");
        assertThat(event.length()).isLessThan(10_000);
        assertThat(event).doesNotContain("\"args\"");
        assertThat(JsonPath.<String>read(event, "$.argsPreview").length()).isLessThanOrEqualTo(2000);
    }

    @Test void pendingListSmallArgsAndScoping() {
        requested(claimed("research", "w1"));
        var body = get("/api/approvals?status=pending", login()).getBody();
        assertThat(JsonPath.<String>read(body, "$[0].args.body")).isEqualTo("ok");
        assertThat(JsonPath.<String>read(body, "$[0].taskId")).isNotBlank();
        UUID user = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES ('u3@example.com', 'x', 'u3') RETURNING id")
                .query(UUID.class).single();
        UUID ws = db.sql("INSERT INTO workspaces (name) VALUES ('ws3') RETURNING id").query(UUID.class).single();
        try {
            db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'owner')").params(ws, user).update();
            String other = tokens.issue(user).token();
            assertThat(JsonPath.<List<?>>read(get("/api/approvals?status=pending", other).getBody(), "$")).isEmpty();
            UUID approval = db.sql("SELECT id FROM agent_approvals").query(UUID.class).single();
            assertThat(decide(approval, "approve", null, other).getStatusCode().value()).isEqualTo(404);
        } finally {
            db.sql("DELETE FROM workspaces WHERE id = ?").param(ws).update();
            db.sql("DELETE FROM users WHERE id = ?").param(user).update();
        }
    }

    @Test void resumeOnlyOnFirstClaimAfterDecision() {
        UUID exec = claimed("research", "w1");
        UUID approval = requested(exec);
        decide(approval, "approve", null, login());
        var first = postInternal("/internal/executions/claim", Map.of("workerId", "w2"));
        assertThat(JsonPath.<String>read(first.getBody(), "$.resume.approvalId")).isEqualTo(approval.toString());
        db.sql("UPDATE agent_executions SET claimed_at = now() - interval '10 minutes' WHERE id = ?").param(exec).update();
        queue.sweepExpiredLeases();
        assertThat(status(exec)).isEqualTo("queued");
        var second = postInternal("/internal/executions/claim", Map.of("workerId", "w3"));
        assertThat(second.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<Object>read(second.getBody(), "$.resume")).isNull();
    }

    @Test void secondInterruptResumesWithSecondApproval() {
        UUID exec = claimed("research", "w1");
        UUID first = requested(exec);
        decide(first, "approve", null, login());
        var one = postInternal("/internal/executions/claim", Map.of("workerId", "w2"));
        assertThat(JsonPath.<String>read(one.getBody(), "$.resume.approvalId")).isEqualTo(first.toString());
        UUID second = UUID.fromString(JsonPath.read(request(exec, "w2", Map.of("body", "again")).getBody(), "$.approvalId"));
        assertThat(second).isNotEqualTo(first);
        decide(second, "reject", "no", login());
        var two = postInternal("/internal/executions/claim", Map.of("workerId", "w3"));
        assertThat(JsonPath.<String>read(two.getBody(), "$.resume.approvalId")).isEqualTo(second.toString());
        assertThat(JsonPath.<String>read(two.getBody(), "$.resume.decision")).isEqualTo("reject");
        assertThat(eventTypes(exec).stream().filter(t -> t.equals("TASK_STARTED")).count()).isEqualTo(1);
    }
}
