package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.auth.TokenService;
import com.virtualoffice.connection.AnthropicGateway;
import com.virtualoffice.execution.ExecutionQueue;
import com.virtualoffice.task.Tasks;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.client.HttpClientErrorException;

@TestPropertySource(properties = {
        "app.pricing.claude-test.input=3", "app.pricing.claude-test.output=15", "app.pricing.claude-test.cache-read=0.3"})
class UsageBudgetApiTest extends IntegrationTest {
    static class StubAnthropic implements AnthropicGateway {
        public void verify(String key) {
            if (!key.startsWith("sk-ant-ok")) throw HttpClientErrorException.create(HttpStatus.UNAUTHORIZED, "no", null, null, null);
        }
    }

    @TestConfiguration
    static class Config {
        @Bean @Primary StubAnthropic stubAnthropic() { return new StubAnthropic(); }
    }

    @Autowired Tasks tasks;
    @Autowired ExecutionQueue queue;
    @Autowired TokenService tokens;
    UUID ws;
    UUID user;

    @BeforeEach void setUp() {
        clean();
        ws = db.sql("SELECT id FROM workspaces ORDER BY created_at LIMIT 1").query(UUID.class).single();
        user = db.sql("SELECT user_id FROM workspace_members WHERE workspace_id = ? AND role = 'owner' LIMIT 1").param(ws).query(UUID.class).single();
        db.sql("""
                INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature)
                VALUES (?, 'claude', 'Claude', 'r', 'robot', 'p', 'anthropic:claude-test', 0.5)""").param(ws).update();
    }

    @AfterEach void clean() {
        db.sql("DELETE FROM usage_records").update();
        db.sql("DELETE FROM execution_events").update();
        db.sql("DELETE FROM agent_executions").update();
        db.sql("DELETE FROM tasks").update();
        db.sql("DELETE FROM agents WHERE slug = 'claude'").update();
        db.sql("DELETE FROM connections WHERE kind = 'anthropic'").update();
        db.sql("DELETE FROM workspace_events WHERE type = 'BUDGET_EXCEEDED'").update();
        db.sql("UPDATE workspaces SET monthly_budget_usd = 20").update();
        db.sql("DELETE FROM users WHERE email = 'usage-m@x.com'").update();
    }

    private ResponseEntity<String> addKey(String key, String token) {
        return post("/api/connections", Map.of("kind", "anthropic", "name", "claude", "token", key), token);
    }

    private ResponseEntity<String> claim() {
        return postInternal("/internal/executions/claim", Map.of("workerId", "w1"));
    }

    private UUID claimedId() {
        var res = claim();
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        return UUID.fromString(JsonPath.read(res.getBody(), "$.executionId"));
    }

    private ResponseEntity<String> complete(UUID exec, String model, long in, long out) {
        return postInternal("/internal/executions/" + exec + "/events", Map.of("workerId", "w1", "type", "TASK_COMPLETED",
                "payload", Map.of("result", "ok", "usage", Map.of("model", model, "inputTokens", in, "outputTokens", out, "cacheReadTokens", 0))));
    }

    private BigDecimal cost(UUID exec) {
        return db.sql("SELECT sum(cost_usd) FROM usage_records WHERE execution_id = ?").param(exec).query(BigDecimal.class).single();
    }

    private int budgetEvents() {
        return db.sql("SELECT count(*) FROM workspace_events WHERE type = 'BUDGET_EXCEEDED'").query(Integer.class).single();
    }

    @Test void anthropicConnectionVerified() {
        String token = login();
        var ok = addKey("sk-ant-ok-1", token);
        assertThat(ok.getStatusCode().value()).isEqualTo(201);
        var bad = addKey("sk-ant-bad", token);
        assertThat(bad.getStatusCode().value()).isEqualTo(400);
        assertThat(JsonPath.<String>read(bad.getBody(), "$.error")).isEqualTo("API key Anthropic không hợp lệ");
        assertThat(bad.getBody()).doesNotContain("sk-ant");
        UUID member = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES ('usage-m@x.com', 'x', 'm') RETURNING id")
                .query(UUID.class).single();
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'member')").params(ws, member).update();
        assertThat(addKey("sk-ant-ok-2", tokens.issue(member).token()).getStatusCode().value()).isEqualTo(403);
        UUID id = UUID.fromString(JsonPath.read(ok.getBody(), "$.id"));
        assertThat(post("/api/connections/" + id + "/refresh", Map.of(), token).getStatusCode().value()).isEqualTo(400);
    }

    @Test void claimCarriesWorkspaceKey() {
        addKey("sk-ant-ok-key", login());
        tasks.create(ws, user, "claude", "hi");
        var res = claim();
        assertThat(JsonPath.<String>read(res.getBody(), "$.connections.anthropic.token")).isEqualTo("sk-ant-ok-key");
        assertThat(JsonPath.<String>read(res.getBody(), "$.connections.anthropic.kind")).isEqualTo("anthropic");
    }

    @Test void claimWithoutKeyLeavesItToTheWorker() {
        UUID task = tasks.create(ws, user, "claude", "hi");
        var res = claim();
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<Map<String, Object>>read(res.getBody(), "$.connections")).doesNotContainKey("anthropic");
        assertThat(db.sql("SELECT status FROM tasks WHERE id = ?").param(task).query(String.class).single()).isEqualTo("running");
    }

    @Test void secretsAreMaskedInToString() {
        var secret = new com.virtualoffice.connection.Connections.Secret("anthropic", "sk-ant-ok-secret");
        assertThat(secret.toString()).doesNotContain("sk-ant");
        var claimed = new ExecutionQueue.Claimed(UUID.randomUUID(), UUID.randomUUID(), ws, "a", "i", Map.of(), Map.of("anthropic", secret), null);
        assertThat(claimed.toString()).doesNotContain("sk-ant");
    }

    @Test void cancelledTaskIsBilled() {
        addKey("sk-ant-ok", login());
        tasks.create(ws, user, "claude", "hi");
        UUID exec = claimedId();
        postInternal("/internal/executions/" + exec + "/events", Map.of("workerId", "w1", "type", "TASK_CANCELLED",
                "payload", Map.of("usage", Map.of("model", "anthropic:claude-test", "inputTokens", 1_000_000, "outputTokens", 0, "cacheReadTokens", 0))));
        assertThat(cost(exec)).isEqualByComparingTo("3.0000");
    }

    @Test void requeuedAfterLostWorkerRunsWhenOverBudget() {
        addKey("sk-ant-ok", login());
        tasks.create(ws, user, "claude", "hi");
        UUID exec = claimedId();
        db.sql("UPDATE workspaces SET monthly_budget_usd = 0 WHERE id = ?").param(ws).update();
        db.sql("UPDATE agent_executions SET claimed_at = now() - interval '10 minutes' WHERE id = ?").param(exec).update();
        queue.sweepExpiredLeases();
        assertThat(claimedId()).isEqualTo(exec);
    }

    @Test void approvedTaskResumesWhenOverBudget() {
        String token = login();
        addKey("sk-ant-ok", token);
        tasks.create(ws, user, "claude", "hi");
        UUID exec = claimedId();
        UUID approval = UUID.fromString(JsonPath.read(postInternal("/internal/executions/" + exec + "/approvals",
                Map.of("workerId", "w1", "tool", "github.x", "args", Map.of())).getBody(), "$.approvalId"));
        db.sql("UPDATE workspaces SET monthly_budget_usd = 0 WHERE id = ?").param(ws).update();
        assertThat(post("/api/approvals/" + approval, Map.of("decision", "approve"), token).getStatusCode().is2xxSuccessful()).isTrue();
        var res = claim();
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<String>read(res.getBody(), "$.executionId")).isEqualTo(exec.toString());
        assertThat(JsonPath.<String>read(res.getBody(), "$.resume.decision")).isEqualTo("approve");
    }

    @Test void usageRecordedWithCost() {
        addKey("sk-ant-ok", login());
        tasks.create(ws, user, "claude", "hi");
        UUID exec = claimedId();
        assertThat(complete(exec, "anthropic:claude-test", 1_000_000, 1_000_000).getStatusCode().value()).isEqualTo(202);
        assertThat(cost(exec)).isEqualByComparingTo("18.0000");
        assertThat(cost(exec).scale()).isEqualTo(4);
        assertThat(complete(exec, "anthropic:claude-test", 1_000_000, 1_000_000).getStatusCode().value()).isEqualTo(409);
        assertThat(db.sql("SELECT count(*) FROM usage_records").query(Integer.class).single()).isEqualTo(1);
    }

    @Test void retryAfterLostWorkerIsBilledOnce() {
        addKey("sk-ant-ok", login());
        tasks.create(ws, user, "claude", "hi");
        UUID exec = claimedId();
        db.sql("UPDATE agent_executions SET claimed_at = now() - interval '10 minutes' WHERE id = ?").param(exec).update();
        queue.sweepExpiredLeases();
        assertThat(claimedId()).isEqualTo(exec);
        postInternal("/internal/executions/" + exec + "/events", Map.of("workerId", "w1", "type", "TASK_FAILED",
                "payload", Map.of("error", "x", "usage", Map.of("model", "anthropic:claude-test", "inputTokens", -5, "outputTokens", 1_000_000, "cacheReadTokens", 0))));
        assertThat(cost(exec)).isEqualByComparingTo("15.0000");
        var negative = exchange(HttpMethod.PATCH, "/api/workspaces/" + ws, Map.of("monthlyBudgetUsd", -1), login(), null);
        assertThat(negative.getStatusCode().value()).isEqualTo(400);
    }

    @Test void unknownModelCostsZero() {
        addKey("sk-ant-ok", login());
        tasks.create(ws, user, "claude", "hi");
        UUID exec = claimedId();
        assertThat(complete(exec, "anthropic:claude-unknown", 1_000_000, 1_000_000).getStatusCode().value()).isEqualTo(202);
        assertThat(cost(exec)).isEqualByComparingTo("0");
        assertThat(db.sql("SELECT status FROM tasks").query(String.class).single()).isEqualTo("completed");
    }

    @Test void overBudgetLeavesTasksQueued() {
        addKey("sk-ant-ok", login());
        db.sql("UPDATE workspaces SET monthly_budget_usd = 10 WHERE id = ?").param(ws).update();
        tasks.create(ws, user, "claude", "first");
        complete(claimedId(), "anthropic:claude-test", 1_000_000, 1_000_000);
        assertThat(budgetEvents()).isEqualTo(1);
        assertThat(db.sql("SELECT payload->>'budgetUsd' FROM workspace_events WHERE type = 'BUDGET_EXCEEDED'").query(String.class).single())
                .isEqualTo("10.00");

        UUID waiting = tasks.create(ws, user, "claude", "second");
        assertThat(claim().getStatusCode().value()).isEqualTo(204);
        assertThat(db.sql("SELECT status FROM tasks WHERE id = ?").param(waiting).query(String.class).single()).isEqualTo("queued");

        UUID local = tasks.create(ws, user, "coding", "ollama");
        var res = claim();
        assertThat(JsonPath.<String>read(res.getBody(), "$.taskId")).isEqualTo(local.toString());
        complete(UUID.fromString(JsonPath.read(res.getBody(), "$.executionId")), "ollama:qwen3", 10, 10);
        assertThat(budgetEvents()).isEqualTo(1);

        var patched = exchange(HttpMethod.PATCH, "/api/workspaces/" + ws, Map.of("monthlyBudgetUsd", 50), login(), null);
        assertThat(patched.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<String>read(claim().getBody(), "$.taskId")).isEqualTo(waiting.toString());
    }

    @Test void runningTaskFinishesWhenBudgetHit() {
        addKey("sk-ant-ok", login());
        tasks.create(ws, user, "claude", "hi");
        UUID exec = claimedId();
        db.sql("UPDATE workspaces SET monthly_budget_usd = 0 WHERE id = ?").param(ws).update();
        assertThat(complete(exec, "anthropic:claude-test", 1_000_000, 0).getStatusCode().value()).isEqualTo(202);
        assertThat(cost(exec)).isEqualByComparingTo("3.0000");
        assertThat(db.sql("SELECT status FROM tasks").query(String.class).single()).isEqualTo("completed");
    }

    @Test void usageReportByAgentAndModel() {
        String token = login();
        addKey("sk-ant-ok", token);
        tasks.create(ws, user, "claude", "a");
        complete(claimedId(), "anthropic:claude-test", 1_000_000, 0);
        tasks.create(ws, user, "coding", "b");
        complete(claimedId(), "ollama:qwen3", 500, 500);
        var res = get("/api/usage?month=" + java.time.YearMonth.now(java.time.ZoneOffset.UTC), token);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<Double>read(res.getBody(), "$.totalUsd")).isEqualTo(3.0);
        assertThat(JsonPath.<Double>read(res.getBody(), "$.budgetUsd")).isEqualTo(20.0);
        assertThat(JsonPath.<Double>read(res.getBody(), "$.byAgent.claude")).isEqualTo(3.0);
        assertThat(JsonPath.<Double>read(res.getBody(), "$.byAgent.coding")).isEqualTo(0.0);
        assertThat(JsonPath.<Double>read(res.getBody(), "$.byModel['anthropic:claude-test']")).isEqualTo(3.0);
        var empty = get("/api/usage?month=2020-01", token);
        assertThat(JsonPath.<Double>read(empty.getBody(), "$.totalUsd")).isEqualTo(0.0);
        assertThat(get("/api/usage?month=nope", token).getStatusCode().value()).isEqualTo(400);
    }
}
