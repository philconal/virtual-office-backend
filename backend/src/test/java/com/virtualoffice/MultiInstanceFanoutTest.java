package com.virtualoffice;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.auth.TokenService;
import com.virtualoffice.execution.ExecutionQueue;
import com.virtualoffice.task.Tasks;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

class MultiInstanceFanoutTest extends IntegrationTest {
    static ConfigurableApplicationContext b;
    static int portB;

    @Autowired TokenService tokens;
    @Autowired Tasks tasks;
    @Autowired ExecutionQueue queue;

    @BeforeEach void startSecondInstance() {
        if (b != null) return;
        b = new SpringApplicationBuilder(VirtualOfficeApplication.class).run("--server.port=0",
                "--spring.datasource.url=" + postgres.getJdbcUrl(), "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--app.jwt-secret=test-jwt-secret-0123456789abcdef0123456789",
                "--app.internal-token=test-internal-token-0123456789abcdef0123",
                "--app.admin-email=admin@example.com", "--app.admin-password=password123",
                "--app.master-key=MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE=", "--app.telegram.poller-enabled=false");
        portB = Integer.parseInt(b.getEnvironment().getProperty("local.server.port"));
    }

    @AfterAll static void stopSecondInstance() {
        if (b != null) b.close();
    }

    private record Client(WebSocketSession session, BlockingQueue<String> messages, CountDownLatch closed) {
        String next() throws InterruptedException {
            return messages.poll(5, SECONDS);
        }

        String nextTaskEvent(long timeoutMs) throws InterruptedException {
            for (String m; (m = messages.poll(timeoutMs, MILLISECONDS)) != null; )
                if (!JsonPath.<String>read(m, "$.type").startsWith("USER_")) return m;
            return null;
        }
    }

    private Client connect(int port, String token, UUID workspace) throws Exception {
        var messages = new LinkedBlockingQueue<String>();
        var closed = new CountDownLatch(1);
        var session = new StandardWebSocketClient().execute(new TextWebSocketHandler() {
            @Override protected void handleTextMessage(WebSocketSession s, TextMessage m) {
                messages.add(m.getPayload());
            }

            @Override public void afterConnectionClosed(WebSocketSession s, CloseStatus status) {
                closed.countDown();
            }
        }, "ws://localhost:" + port + "/ws?token=" + token + "&workspace=" + workspace).get(5, SECONDS);
        var c = new Client(session, messages, closed);
        assertThat(JsonPath.<String>read(c.next(), "$.type")).isEqualTo("SNAPSHOT");
        return c;
    }

    private UUID workspace() {
        return db.sql("SELECT id FROM workspaces ORDER BY created_at LIMIT 1").query(UUID.class).single();
    }

    private UUID adminId() {
        return db.sql("SELECT id FROM users WHERE email = 'admin@example.com'").query(UUID.class).single();
    }

    private UUID member() {
        UUID id = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES (?, 'x', 'Mem') RETURNING id")
                .param("mem" + UUID.randomUUID() + "@example.com").query(UUID.class).single();
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'member')").params(workspace(), id).update();
        return id;
    }

    @Test void eventFromInstanceAReachesClientOnInstanceB() throws Exception {
        var onB = connect(portB, tokens.issue(adminId()).token(), workspace());
        var onA = connect(port, tokens.issue(adminId()).token(), workspace());
        tasks.create(workspace(), adminId(), "coding", "fan out");
        postInternal("/internal/executions/claim", Map.of("workerId", "w1"));
        assertThat(JsonPath.<String>read(onB.nextTaskEvent(5000), "$.type")).isEqualTo("AGENT_STATUS_CHANGED");
        assertThat(JsonPath.<String>read(onB.nextTaskEvent(5000), "$.type")).isEqualTo("TASK_STARTED");
        assertThat(JsonPath.<String>read(onA.nextTaskEvent(5000), "$.type")).isEqualTo("AGENT_STATUS_CHANGED");
        assertThat(JsonPath.<String>read(onA.nextTaskEvent(5000), "$.type")).isEqualTo("TASK_STARTED");
        assertThat(onA.nextTaskEvent(500)).isNull();
        assertThat(onB.nextTaskEvent(500)).isNull();
        onA.session().close();
        onB.session().close();
    }

    @Test void presenceCrossesInstances() throws Exception {
        UUID mem = member();
        var onB = connect(portB, tokens.issue(adminId()).token(), workspace());
        var onA = connect(port, tokens.issue(mem).token(), workspace());
        onA.session().sendMessage(new TextMessage("{\"type\":\"PRESENCE\",\"x\":1,\"z\":2,\"rotY\":0}"));
        var m = onB.next();
        assertThat(JsonPath.<String>read(m, "$.type")).isEqualTo("USER_PRESENCE");
        assertThat(JsonPath.<String>read(m, "$.payload.displayName")).isEqualTo("Mem");
        assertThat(onA.messages().poll(500, MILLISECONDS)).isNull();
        onA.session().close();
        assertThat(JsonPath.<String>read(onB.next(), "$.type")).isEqualTo("USER_LEFT");
        onB.session().close();
        db.sql("DELETE FROM users WHERE id = ?").param(mem).update();
    }

    private void killListeners() {
        db.sql("""
                SELECT pg_terminate_backend(pid) FROM pg_stat_activity
                WHERE datname = current_database() AND pid <> pg_backend_pid() AND (query LIKE 'LISTEN%' OR query = 'SELECT 1')""")
                .query().listOfRows();
    }

    @Test void listenerReconnectsAndResyncsClients() throws Exception {
        UUID mem = member();
        var stale = connect(portB, tokens.issue(mem).token(), workspace());
        stale.session().sendMessage(new TextMessage("{\"type\":\"PRESENCE\",\"x\":1,\"z\":2,\"rotY\":0}"));
        killListeners();
        assertThat(stale.closed().await(5, SECONDS)).isTrue();
        queue.publishWorkspace(workspace(), "MISSED", null, Map.of());
        var fresh = connect(portB, tokens.issue(adminId()).token(), workspace());
        assertThat(JsonPath.<java.util.List<Object>>read(get("/api/events?limit=50", login()).getBody(), "$[?(@.type == 'MISSED')]")).isNotEmpty();
        String received = null;
        long deadline = System.currentTimeMillis() + 5000;
        while (received == null && System.currentTimeMillis() < deadline) {
            queue.publishWorkspace(workspace(), "PING", null, Map.of());
            // MISSED có thể tới muộn: NOTIFY của nó tới B sau khi fresh đã kết nối. Chỉ cần sự kiện chảy lại, nên chờ PING.
            String m = fresh.messages().poll(250, MILLISECONDS);
            if (m != null && "PING".equals(JsonPath.read(m, "$.type"))) received = m;
        }
        assertThat(received).isNotNull();
        assertThat(JsonPath.<String>read(received, "$.type")).isEqualTo("PING");
        fresh.session().close();
        db.sql("DELETE FROM users WHERE id = ?").param(mem).update();
    }

    @Test void removingMemberClosesTheirSocketOnOtherInstance() throws Exception {
        UUID mem = member();
        var onB = connect(portB, tokens.issue(mem).token(), workspace());
        var res = exchange(HttpMethod.DELETE, "/api/members/" + mem, null, login(), workspace());
        assertThat(res.getStatusCode().value()).isEqualTo(204);
        assertThat(onB.closed().await(5, SECONDS)).isTrue();
        db.sql("DELETE FROM users WHERE id = ?").param(mem).update();
    }
}
