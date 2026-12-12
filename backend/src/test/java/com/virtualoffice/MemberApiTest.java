package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

class MemberApiTest extends IntegrationTest {
    @org.springframework.beans.factory.annotation.Autowired com.virtualoffice.workspace.Members members;

    @BeforeEach @AfterEach void clean() {
        db.sql("DELETE FROM users WHERE email <> 'admin@example.com'").update();
        db.sql("UPDATE workspace_members SET role = 'owner'").update();
    }

    private UUID adminId() {
        return db.sql("SELECT id FROM users WHERE email = 'admin@example.com'").query(UUID.class).single();
    }

    private UUID member(String email) {
        UUID id = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES (?, 'x', ?) RETURNING id")
                .params(email, email).query(UUID.class).single();
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) SELECT workspace_id, ?, 'member' FROM workspace_members LIMIT 1")
                .param(id).update();
        return id;
    }

    private ResponseEntity<String> send(HttpMethod m, String path, Object body) {
        var req = http().method(m).uri(path).headers(h -> h.setBearerAuth(login()));
        return (body == null ? req : req.body(body)).retrieve().toEntity(String.class);
    }

    @Test void memberOfAnotherWorkspaceIs404() {
        UUID d = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES ('d@x.com', 'x', 'd') RETURNING id").query(UUID.class).single();
        UUID other = db.sql("INSERT INTO workspaces (name) VALUES ('other-ws') RETURNING id").query(UUID.class).single();
        try {
            db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'owner')").params(other, d).update();
            assertThat(send(HttpMethod.PATCH, "/api/members/" + d, Map.of("role", "member")).getStatusCode().value()).isEqualTo(404);
            assertThat(send(HttpMethod.DELETE, "/api/members/" + d, null).getStatusCode().value()).isEqualTo(404);
            assertThat(db.sql("SELECT role FROM workspace_members WHERE user_id = ?").param(d).query(String.class).single()).isEqualTo("owner");
        } finally {
            db.sql("DELETE FROM workspaces WHERE id = ?").param(other).update();
        }
    }

    @Test void twoOwnersDemotingEachOtherLeaveOne() throws Exception {
        UUID b = member("b@x.com");
        db.sql("UPDATE workspace_members SET role = 'owner'").update();
        UUID ws = db.sql("SELECT workspace_id FROM workspace_members LIMIT 1").query(UUID.class).single();
        UUID admin = adminId();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        java.util.function.Function<UUID, java.util.concurrent.Future<Integer>> demote = target -> pool.submit(() -> {
            start.await();
            try {
                members.changeRole(ws, target, "member");
                return 204;
            } catch (org.springframework.web.server.ResponseStatusException e) {
                return e.getStatusCode().value();
            }
        });
        var calls = List.of(demote.apply(b), demote.apply(admin));
        start.countDown();
        var codes = List.of(calls.get(0).get(), calls.get(1).get());
        pool.shutdown();
        assertThat(codes).containsExactlyInAnyOrder(204, 409);
        assertThat(db.sql("SELECT count(*) FROM workspace_members WHERE role = 'owner'").query(Long.class).single()).isEqualTo(1);
    }

    @Test void listMembers() {
        member("b@x.com");
        var res = get("/api/members", login());
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<List<String>>read(res.getBody(), "$[*].email")).containsExactly("admin@example.com", "b@x.com");
        assertThat(JsonPath.<List<String>>read(res.getBody(), "$[*].role")).containsExactly("owner", "member");
    }

    @Test void changeRoleAndRemove() {
        UUID b = member("b@x.com");
        assertThat(send(HttpMethod.PATCH, "/api/members/" + b, Map.of("role", "owner")).getStatusCode().value()).isEqualTo(204);
        assertThat(db.sql("SELECT role FROM workspace_members WHERE user_id = ?").param(b).query(String.class).single()).isEqualTo("owner");
        assertThat(send(HttpMethod.PATCH, "/api/members/" + b, Map.of("role", "boss")).getStatusCode().value()).isEqualTo(400);
        assertThat(send(HttpMethod.DELETE, "/api/members/" + b, null).getStatusCode().value()).isEqualTo(204);
        assertThat(db.sql("SELECT count(*) FROM workspace_members WHERE user_id = ?").param(b).query(Long.class).single()).isZero();
        assertThat(send(HttpMethod.DELETE, "/api/members/" + b, null).getStatusCode().value()).isEqualTo(404);
    }

    @Test void lastOwnerProtected() {
        member("b@x.com");
        var demote = send(HttpMethod.PATCH, "/api/members/" + adminId(), Map.of("role", "member"));
        assertThat(demote.getStatusCode().value()).isEqualTo(409);
        assertThat(send(HttpMethod.DELETE, "/api/members/" + adminId(), null).getStatusCode().value()).isEqualTo(409);
        assertThat(send(HttpMethod.PATCH, "/api/members/" + adminId(), Map.of("role", "owner")).getStatusCode().value()).isEqualTo(204);
    }

    @Test void ownerCanLeaveWhenAnotherOwnerExists() {
        UUID b = member("b@x.com");
        send(HttpMethod.PATCH, "/api/members/" + b, Map.of("role", "owner"));
        assertThat(send(HttpMethod.PATCH, "/api/members/" + adminId(), Map.of("role", "member")).getStatusCode().value()).isEqualTo(204);
    }
}
