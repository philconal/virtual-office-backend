package com.virtualoffice;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.auth.TokenService;
import com.virtualoffice.task.Tasks;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

class WebSocketTest extends IntegrationTest {
    @Autowired Tasks tasks;
    @Autowired TokenService tokens;

    @BeforeEach void clean() {
        db.sql("DELETE FROM execution_events").update();
        db.sql("DELETE FROM agent_executions").update();
        db.sql("DELETE FROM tasks").update();
    }

    private record Client(WebSocketSession session, BlockingQueue<String> messages) {
        String next() throws InterruptedException {
            return messages.poll(5, SECONDS);
        }

        void close() throws Exception {
            session.close(CloseStatus.NORMAL);
        }
    }

    private Client connect(String token) throws Exception {
        var queue = new LinkedBlockingQueue<String>();
        var session = new StandardWebSocketClient().execute(new TextWebSocketHandler() {
            @Override protected void handleTextMessage(WebSocketSession s, TextMessage m) {
                queue.add(m.getPayload());
            }
        }, "ws://localhost:" + port + "/ws" + (token == null ? "" : "?token=" + token)).get(5, SECONDS);
        return new Client(session, queue);
    }

    private UUID task(String slug, String text) {
        UUID w = db.sql("SELECT id FROM workspaces ORDER BY created_at LIMIT 1").query(UUID.class).single();
        UUID u = db.sql("SELECT id FROM users ORDER BY created_at LIMIT 1").query(UUID.class).single();
        return tasks.create(w, u, slug, text);
    }

    private String claim() {
        return postInternal("/internal/executions/claim", Map.of("workerId", "w1")).getBody();
    }

    @Test void snapshotFirst() throws Exception {
        var c = connect(login());
        var m = c.next();
        assertThat(JsonPath.<String>read(m, "$.type")).isEqualTo("SNAPSHOT");
        assertThat(JsonPath.<String>read(m, "$.eventId")).isEqualTo("snapshot");
        assertThat(JsonPath.<Map<String, String>>read(m, "$.payload.agents"))
                .containsEntry("assistant", "idle").containsEntry("coding", "idle").containsEntry("research", "idle");
        c.close();
    }

    @Test void rejectsMissingOrBadToken() {
        assertThatThrownBy(() -> connect(null)).isInstanceOf(ExecutionException.class);
        assertThatThrownBy(() -> connect("garbage")).isInstanceOf(ExecutionException.class);
        assertThatThrownBy(() -> connect(expiredToken())).isInstanceOf(ExecutionException.class);
    }

    @Test void streamsClaimAndWorkerEvents() throws Exception {
        var c = connect(login());
        assertThat(JsonPath.<String>read(c.next(), "$.type")).isEqualTo("SNAPSHOT");
        UUID taskId = task("coding", "build it");
        String execution = JsonPath.read(claim(), "$.executionId");
        var status = c.next();
        assertThat(JsonPath.<String>read(status, "$.type")).isEqualTo("AGENT_STATUS_CHANGED");
        assertThat(JsonPath.<String>read(status, "$.payload.status")).isEqualTo("working");
        var started = c.next();
        assertThat(JsonPath.<String>read(started, "$.type")).isEqualTo("TASK_STARTED");
        assertThat(JsonPath.<String>read(started, "$.payload.input")).isEqualTo("build it");
        postInternal("/internal/executions/" + execution + "/events",
                Map.of("workerId", "w1", "type", "AGENT_MESSAGE", "payload", Map.of("text", "hello")));
        var msg = c.next();
        assertThat(JsonPath.<String>read(msg, "$.type")).isEqualTo("AGENT_MESSAGE");
        assertThat(JsonPath.<String>read(msg, "$.eventId")).isNotBlank();
        assertThat(JsonPath.<String>read(msg, "$.agentId")).isEqualTo("coding");
        assertThat(JsonPath.<String>read(msg, "$.taskId")).isEqualTo(taskId.toString());
        assertThat(JsonPath.<String>read(msg, "$.ts")).isNotBlank();
        assertThat(JsonPath.<String>read(msg, "$.payload.text")).isEqualTo("hello");
        c.close();
    }

    @Test void otherWorkspaceSeesNothing() throws Exception {
        UUID user = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES ('ws-u2@example.com', 'x', 'u2') RETURNING id")
                .query(UUID.class).single();
        UUID ws = db.sql("INSERT INTO workspaces (name) VALUES ('ws-other') RETURNING id").query(UUID.class).single();
        try {
            db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'owner')").params(ws, user).update();
            var other = connect(tokens.issue(user).token());
            assertThat(JsonPath.<String>read(other.next(), "$.type")).isEqualTo("SNAPSHOT");
            task("coding", "mine");
            claim();
            assertThat(other.messages().poll(1, SECONDS)).isNull();
            other.close();
        } finally {
            db.sql("DELETE FROM workspaces WHERE id = ?").param(ws).update();
            db.sql("DELETE FROM users WHERE id = ?").param(user).update();
        }
    }

    @Test void snapshotReflectsRunningFromDb() throws Exception {
        task("coding", "running");
        claim();
        var c = connect(login());
        assertThat(JsonPath.<String>read(c.next(), "$.payload.agents.coding")).isEqualTo("working");
        c.close();
    }
}
