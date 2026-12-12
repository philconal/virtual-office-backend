package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;

class InviteApiTest extends IntegrationTest {
    @Autowired PasswordEncoder encoder;

    @BeforeEach @AfterEach void clean() {
        db.sql("DELETE FROM invites").update();
        db.sql("DELETE FROM users WHERE email <> 'admin@example.com'").update();
        db.sql("DELETE FROM workspaces WHERE name <> 'Văn phòng của tôi'").update();
    }

    private UUID adminWorkspace() {
        return db.sql("SELECT id FROM workspaces WHERE name = 'Văn phòng của tôi'").query(UUID.class).single();
    }

    private String invite(String email, String role) {
        var res = post("/api/members/invites", Map.of("email", email, "role", role), login());
        assertThat(res.getStatusCode().value()).isEqualTo(201);
        String url = JsonPath.read(res.getBody(), "$.inviteUrl");
        assertThat(url).startsWith("/#/invite/");
        return url.substring("/#/invite/".length());
    }

    private UUID user(String email, String password) {
        return db.sql("INSERT INTO users (email, password_hash, display_name) VALUES (?, ?, ?) RETURNING id")
                .params(email, encoder.encode(password), email.split("@")[0]).query(UUID.class).single();
    }

    private ResponseEntity<String> accept(String token, Map<String, String> body) {
        return post("/api/invites/" + token + "/accept", body, null);
    }

    @Test void inviteNewUserAndAccept() {
        String token = invite("b@x.com", "member");
        var peek = get("/api/invites/" + token, null);
        assertThat(peek.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<Boolean>read(peek.getBody(), "$.existingUser")).isFalse();
        assertThat(JsonPath.<String>read(peek.getBody(), "$.email")).isEqualTo("b@x.com");
        assertThat(JsonPath.<String>read(peek.getBody(), "$.workspaceName")).isEqualTo("Văn phòng của tôi");

        var res = accept(token, Map.of("displayName", "Bee", "password", "password456"));
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<String>read(res.getBody(), "$.workspaceId")).isEqualTo(adminWorkspace().toString());
        assertThat(JsonPath.<String>read(res.getBody(), "$.expiresAt")).isNotBlank();
        String bToken = JsonPath.read(res.getBody(), "$.token");
        var me = get("/api/me", bToken);
        assertThat(JsonPath.<String>read(me.getBody(), "$.email")).isEqualTo("b@x.com");
        assertThat(JsonPath.<String>read(me.getBody(), "$.workspace.id")).isEqualTo(adminWorkspace().toString());
        assertThat(db.sql("SELECT role FROM workspace_members m JOIN users u ON u.id = m.user_id WHERE u.email = 'b@x.com'")
                .query(String.class).single()).isEqualTo("member");
    }

    @Test void newUserNeedsLongPassword() {
        String token = invite("b@x.com", "member");
        assertThat(accept(token, Map.of("displayName", "Bee", "password", "short")).getStatusCode().value()).isEqualTo(400);
        assertThat(accept(token, Map.of("displayName", "Bee", "password", "password456")).getStatusCode().value()).isEqualTo(200);
    }

    @Test void inviteExistingUserNeedsPassword() {
        user("c@x.com", "secret-pass-1");
        String token = invite("c@x.com", "member");
        assertThat(JsonPath.<Boolean>read(get("/api/invites/" + token, null).getBody(), "$.existingUser")).isTrue();
        assertThat(accept(token, Map.of("password", "wrong-password")).getStatusCode().value()).isEqualTo(401);
        var ok = accept(token, Map.of("password", "secret-pass-1"));
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        assertThat(db.sql("SELECT count(*) FROM workspace_members m JOIN users u ON u.id = m.user_id WHERE u.email = 'c@x.com'")
                .query(Long.class).single()).isEqualTo(1);
    }

    @Test void tokenStoredHashedAndSingleUse() throws Exception {
        String token = invite("b@x.com", "member");
        String stored = db.sql("SELECT token_hash FROM invites").query(String.class).single();
        assertThat(stored).isNotEqualTo(token).doesNotContain(token);
        assertThat(db.sql("SELECT expires_at > now() + interval '6 days 23 hours' FROM invites").query(Boolean.class).single()).isTrue();

        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        List<Future<Integer>> results = List.of(0, 1).stream().map(i -> pool.submit(() -> {
            start.await();
            return accept(token, Map.of("displayName", "Bee", "password", "password456")).getStatusCode().value();
        })).toList();
        start.countDown();
        var codes = List.of(results.get(0).get(), results.get(1).get());
        pool.shutdown();
        assertThat(codes).containsExactlyInAnyOrder(200, 410);
        assertThat(db.sql("SELECT count(*) FROM users WHERE email = 'b@x.com'").query(Long.class).single()).isEqualTo(1);
        assertThat(accept(token, Map.of("displayName", "Bee", "password", "password456")).getStatusCode().value()).isEqualTo(410);
        assertThat(get("/api/invites/" + token, null).getStatusCode().value()).isEqualTo(410);
    }

    @Test void wrongPasswordDoesNotBurnInvite() {
        user("c@x.com", "secret-pass-1");
        String token = invite("c@x.com", "member");
        accept(token, Map.of("password", "wrong-password"));
        assertThat(accept(token, Map.of("password", "secret-pass-1")).getStatusCode().value()).isEqualTo(200);
    }

    @Test void expiredInviteIs410() {
        String token = invite("b@x.com", "member");
        db.sql("UPDATE invites SET expires_at = now() - interval '1 second'").update();
        assertThat(get("/api/invites/" + token, null).getStatusCode().value()).isEqualTo(410);
        assertThat(accept(token, Map.of("displayName", "Bee", "password", "password456")).getStatusCode().value()).isEqualTo(410);
    }

    @Test void inviteDiesWhenInviterLosesOwnership() {
        UUID other = user("o@x.com", "secret-pass-1");
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'owner')").params(adminWorkspace(), other).update();
        String token = invite("b@x.com", "owner");
        db.sql("UPDATE workspace_members SET role = 'member' WHERE user_id = (SELECT id FROM users WHERE email = 'admin@example.com')").update();
        assertThat(accept(token, Map.of("displayName", "Bee", "password", "password456")).getStatusCode().value()).isEqualTo(410);
        assertThat(db.sql("SELECT count(*) FROM users WHERE email = 'b@x.com'").query(Long.class).single()).isZero();
        db.sql("UPDATE workspace_members SET role = 'owner'").update();
    }

    @Test void sameNewEmailFromTwoInvitesNeverFails500() throws Exception {
        String t1 = invite("b@x.com", "member");
        String t2 = invite("b@x.com", "member");
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        var results = List.of(Map.of("t", t1, "p", "password-one"), Map.of("t", t2, "p", "password-two")).stream().map(m -> pool.submit(() -> {
            start.await();
            return accept(m.get("t"), Map.of("displayName", "Bee", "password", m.get("p"))).getStatusCode().value();
        })).toList();
        start.countDown();
        var codes = List.of(results.get(0).get(), results.get(1).get());
        pool.shutdown();
        assertThat(codes).contains(200).allMatch(c -> c == 200 || c == 401 || c == 409);
        assertThat(db.sql("SELECT count(*) FROM users WHERE email = 'b@x.com'").query(Long.class).single()).isEqualTo(1);
    }

    @Test void unknownTokenIs404() {
        assertThat(get("/api/invites/nope", null).getStatusCode().value()).isEqualTo(404);
    }

    @Test void onlyOwnerManagesMembers() {
        String token = invite("b@x.com", "member");
        String bToken = JsonPath.read(accept(token, Map.of("displayName", "Bee", "password", "password456")).getBody(), "$.token");
        var res = post("/api/members/invites", Map.of("email", "z@x.com", "role", "member"), bToken);
        assertThat(res.getStatusCode().value()).isEqualTo(403);
        assertThat(JsonPath.<String>read(res.getBody(), "$.error")).isEqualTo("Bạn không có quyền thực hiện thao tác này");
    }

    @Test void inviteExistingMemberIs409() {
        assertThat(post("/api/members/invites", Map.of("email", "admin@example.com", "role", "member"), login()).getStatusCode().value())
                .isEqualTo(409);
    }

    @Test void invalidInviteBodyIs400() {
        assertThat(post("/api/members/invites", Map.of("email", "not-an-email", "role", "member"), login()).getStatusCode().value()).isEqualTo(400);
        assertThat(post("/api/members/invites", Map.of("email", "b@x.com", "role", "boss"), login()).getStatusCode().value()).isEqualTo(400);
    }
}
