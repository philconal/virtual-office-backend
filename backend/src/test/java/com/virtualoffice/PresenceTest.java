package com.virtualoffice;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.auth.TokenService;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

class PresenceTest extends IntegrationTest {
    @Autowired TokenService tokens;
    private final List<UUID> users = new ArrayList<>();
    private final List<UUID> workspaces = new ArrayList<>();

    @AfterEach void cleanup() {
        users.forEach(u -> db.sql("DELETE FROM workspace_members WHERE user_id = ?").param(u).update());
        workspaces.forEach(w -> db.sql("DELETE FROM workspaces WHERE id = ?").param(w).update());
        users.forEach(u -> db.sql("DELETE FROM users WHERE id = ?").param(u).update());
    }

    private record Client(WebSocketSession session, BlockingQueue<String> messages) {
        String next() throws InterruptedException {
            return messages.poll(5, SECONDS);
        }

        String nextOfType(String type) throws InterruptedException {
            for (String m = next(); m != null; m = next()) if (type.equals(JsonPath.read(m, "$.type"))) return m;
            return null;
        }

        void move(double x) throws Exception {
            session.sendMessage(new TextMessage("{\"type\":\"PRESENCE\",\"x\":" + x + ",\"z\":2,\"rotY\":0.5,\"anim\":\"Idle\"}"));
        }

        void close() throws Exception {
            session.close(CloseStatus.NORMAL);
        }
    }

    private UUID user(String name, UUID workspace) {
        UUID id = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES (?, 'x', ?) RETURNING id")
                .params(name.toLowerCase() + UUID.randomUUID() + "@example.com", name).query(UUID.class).single();
        users.add(id);
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'member')").params(workspace, id).update();
        return id;
    }

    private UUID workspace() {
        return db.sql("SELECT id FROM workspaces ORDER BY created_at LIMIT 1").query(UUID.class).single();
    }

    private Client connect(UUID user, UUID workspace) throws Exception {
        var c = open(user, workspace);
        assertThat(JsonPath.<String>read(c.next(), "$.type")).isEqualTo("SNAPSHOT");
        return c;
    }

    private Client open(UUID user, UUID workspace) throws Exception {
        var queue = new LinkedBlockingQueue<String>();
        var session = new StandardWebSocketClient().execute(new TextWebSocketHandler() {
            @Override protected void handleTextMessage(WebSocketSession s, TextMessage m) {
                queue.add(m.getPayload());
            }
        }, "ws://localhost:" + port + "/ws?token=" + tokens.issue(user).token() + "&workspace=" + workspace).get(5, SECONDS);
        return new Client(session, queue);
    }

    @Test void presenceReachesOthersNotSelf() throws Exception {
        UUID w = workspace();
        var a = connect(user("Alice", w), w);
        var b = connect(user("Bob", w), w);
        a.move(1.5);
        var m = b.next();
        assertThat(JsonPath.<String>read(m, "$.type")).isEqualTo("USER_PRESENCE");
        assertThat(JsonPath.<String>read(m, "$.payload.displayName")).isEqualTo("Alice");
        assertThat(JsonPath.<String>read(m, "$.payload.avatarColor")).isEqualTo("#c8a88f");
        assertThat(JsonPath.<Double>read(m, "$.payload.x")).isEqualTo(1.5);
        assertThat(a.messages().poll(500, java.util.concurrent.TimeUnit.MILLISECONDS)).isNull();
        a.close();
        b.close();
    }

    @Test void presenceRateLimited() throws Exception {
        UUID w = workspace();
        var a = connect(user("Alice", w), w);
        var b = connect(user("Bob", w), w);
        for (int i = 0; i < 50; i++) a.move(i);
        int got = 0;
        while (b.messages().poll(700, java.util.concurrent.TimeUnit.MILLISECONDS) != null) got++;
        assertThat(got).isBetween(1, 10);
        a.close();
        b.close();
    }

    @Test void userLeftAfterLastTab() throws Exception {
        UUID w = workspace();
        UUID alice = user("Alice", w);
        var a1 = connect(alice, w);
        var a2 = connect(alice, w);
        var b = connect(user("Bob", w), w);
        a1.move(1);
        assertThat(JsonPath.<String>read(b.next(), "$.type")).isEqualTo("USER_PRESENCE");
        a2.close();
        assertThat(b.messages().poll(700, java.util.concurrent.TimeUnit.MILLISECONDS)).isNull();
        a1.close();
        var left = b.next();
        assertThat(JsonPath.<String>read(left, "$.type")).isEqualTo("USER_LEFT");
        assertThat(JsonPath.<String>read(left, "$.payload.userId")).isEqualTo(alice.toString());
        b.close();
    }

    @Test void snapshotListsPresentUsers() throws Exception {
        UUID w = db.sql("INSERT INTO workspaces (name) VALUES ('presence-snapshot') RETURNING id").query(UUID.class).single();
        workspaces.add(w);
        UUID alice = user("Alice", w);
        var a = connect(alice, w);
        a.move(3);
        var b = connect(user("Bob", w), w);
        a.move(4);
        b.close();
        UUID carol = user("Carol", w);
        String snapshot = null;
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            var c = open(carol, w);
            snapshot = c.next();
            c.close();
            if (JsonPath.<List<Double>>read(snapshot, "$.payload.users[*].x").equals(List.of(4.0))) break;
            Thread.sleep(100);
        }
        assertThat(JsonPath.<List<String>>read(snapshot, "$.payload.users[*].displayName")).containsExactly("Alice");
        assertThat(JsonPath.<Double>read(snapshot, "$.payload.users[0].x")).isEqualTo(4.0);
        a.close();
    }

    @Test void presenceIsolatedByWorkspace() throws Exception {
        UUID w = workspace();
        UUID other = db.sql("INSERT INTO workspaces (name) VALUES ('presence-other') RETURNING id").query(UUID.class).single();
        workspaces.add(other);
        var a = connect(user("Alice", w), w);
        var c = connect(user("Carol", other), other);
        a.move(1);
        assertThat(c.messages().poll(700, java.util.concurrent.TimeUnit.MILLISECONDS)).isNull();
        a.close();
        c.close();
    }
}
