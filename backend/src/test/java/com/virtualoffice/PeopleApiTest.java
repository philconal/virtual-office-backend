package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.auth.TokenService;
import com.virtualoffice.connection.Crypto;
import com.virtualoffice.connection.MicrosoftGateway;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.client.HttpClientErrorException;

@TestPropertySource(properties = {"app.public-api-url=https://api.test", "app.web-url=https://office.test/",
        "app.people-fake=true"})
class PeopleApiTest extends IntegrationTest {
    static final String TENANT = "11111111-1111-1111-1111-111111111111";
    static final String ALICE = "aaaaaaaa-0000-0000-0000-000000000001";

    static class StubMicrosoft implements MicrosoftGateway {
        volatile boolean badSecret;
        volatile String signInTenant = TENANT;
        volatile String signInObject = ALICE;
        volatile String lastNonce;
        volatile String lastVerifier;

        public void verify(App app) {
            if (badSecret) throw HttpClientErrorException.create(HttpStatus.UNAUTHORIZED, "no", null, null, null);
        }

        public Optional<DirectoryUser> findUser(App app, String email) {
            return switch (email) {
                case "alice@corp.test" -> Optional.of(new DirectoryUser(ALICE, "alice@corp.test", "Alice"));
                case "bob@corp.test" -> Optional.of(new DirectoryUser("bbbbbbbb-0000-0000-0000-000000000002", "bob@corp.test", "Bob"));
                default -> Optional.empty();
            };
        }

        public String authorizeUrl(App app, String redirectUri, String state, String nonce, String challenge) {
            lastNonce = nonce;
            return "https://login.test/" + app.tenantId() + "/authorize?redirect_uri=" + redirectUri + "&state=" + state;
        }

        public SignedIn redeem(App app, String code, String redirectUri, String verifier) {
            lastVerifier = verifier;
            return new SignedIn(signInTenant, signInObject, lastNonce);
        }

        volatile boolean presenceDown;
        volatile Map<String, Presence> presence = Map.of();
        volatile Map<String, List<BusySlot>> calendar = Map.of();
        final java.util.concurrent.atomic.AtomicInteger presenceCalls = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger calendarCalls = new java.util.concurrent.atomic.AtomicInteger();

        public Map<String, Presence> presences(App app, List<String> ids) {
            presenceCalls.incrementAndGet();
            if (presenceDown) throw new IllegalStateException("graph down");
            return presence;
        }

        public Map<String, List<BusySlot>> schedules(App app, List<String> emails, java.time.Instant from, java.time.Instant to) {
            calendarCalls.incrementAndGet();
            return calendar;
        }
    }

    @TestConfiguration
    static class Config {
        @Bean @Primary StubMicrosoft stubMicrosoft() { return new StubMicrosoft(); }
    }

    @Autowired StubMicrosoft stub;
    @Autowired Crypto crypto;
    @Autowired TokenService tokens;
    @Autowired com.virtualoffice.people.PersonPoller poller;

    @BeforeEach @AfterEach void clean() {
        stub.badSecret = false;
        stub.presenceDown = false;
        stub.presence = Map.of();
        stub.calendar = Map.of();
        stub.signInTenant = TENANT;
        stub.signInObject = ALICE;
        db.sql("DELETE FROM person_links").update();
        db.sql("DELETE FROM connections WHERE kind = 'microsoft'").update();
        db.sql("DELETE FROM users WHERE email = 'people-member@x.com'").update();
    }

    private ResponseEntity<String> createConnection() {
        return post("/api/connections", Map.of("kind", "microsoft", "name", "Corp", "token", "s3cret-value",
                "tenantId", TENANT, "clientId", "client-1"), login());
    }

    private UUID connection() {
        return UUID.fromString(JsonPath.read(createConnection().getBody(), "$.id"));
    }

    private ResponseEntity<String> link(String agent, UUID conn, String email, String token) {
        return post("/api/agents/" + agent + "/person", Map.of("connectionId", conn.toString(), "email", email), token);
    }

    private String consentToken(ResponseEntity<String> linked) {
        String url = JsonPath.read(linked.getBody(), "$.consentUrl");
        assertThat(url).startsWith("/#/consent/");
        return url.substring("/#/consent/".length());
    }

    /** Chạy trọn đăng nhập: start → (Microsoft) → callback. Trả URL web được chuyển về. */
    private String signIn(String token, String action, boolean withCookie) {
        var start = get("/api/people/consent/" + token + "/start?action=" + action, null);
        assertThat(start.getStatusCode().value()).isEqualTo(302);
        String location = start.getHeaders().getLocation().toString();
        assertThat(location).startsWith("https://login.test/" + TENANT + "/authorize?redirect_uri=https://api.test/api/people/consent/callback");
        String state = location.substring(location.indexOf("&state=") + 7);
        String setCookie = start.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).contains("HttpOnly").contains("Secure").contains("SameSite=Lax");
        String cookie = setCookie.substring(0, setCookie.indexOf(';'));
        var cb = http().get().uri("/api/people/consent/callback?code=abc&state={s}", URLDecoder.decode(state, StandardCharsets.UTF_8))
                .headers(h -> { if (withCookie) h.add(HttpHeaders.COOKIE, cookie); }).retrieve().toEntity(String.class);
        assertThat(cb.getStatusCode().value()).isEqualTo(302);
        return cb.getHeaders().getLocation().toString();
    }

    private String consent(String agent) {
        return db.sql("SELECT p.consent FROM person_links p JOIN agents a ON a.id = p.agent_id WHERE a.slug = ?")
                .param(agent).query(String.class).single();
    }

    @Test void microsoftConnectionKeepsSecretEncrypted() {
        var res = createConnection();
        assertThat(res.getStatusCode().value()).isEqualTo(201);
        UUID id = UUID.fromString(JsonPath.read(res.getBody(), "$.id"));
        byte[] cred = db.sql("SELECT credentials FROM connections WHERE id = ?").param(id).query(byte[].class).single();
        assertThat(new String(cred, StandardCharsets.ISO_8859_1)).doesNotContain("s3cret");
        assertThat(crypto.decrypt(cred)).contains("s3cret-value");
        String list = get("/api/connections", login()).getBody();
        assertThat(list).contains(TENANT).contains("client-1").doesNotContain("s3cret");

        stub.badSecret = true;
        assertThat(createConnection().getStatusCode().value()).isEqualTo(400);
    }

    @Test void linkRulesAndOwnerOnly() {
        UUID conn = connection();
        var linked = link("coding", conn, "Alice@Corp.test", login());
        assertThat(linked.getStatusCode().value()).isEqualTo(201);
        assertThat(JsonPath.<String>read(linked.getBody(), "$.link.consent")).isEqualTo("pending");
        assertThat(JsonPath.<String>read(linked.getBody(), "$.link.displayName")).isEqualTo("Alice");

        // Một agent một người; một người một agent mỗi workspace.
        assertThat(link("coding", conn, "bob@corp.test", login()).getStatusCode().value()).isEqualTo(409);
        // Lấy agent khác qua API để đúng workspace của admin: test khác tạo thêm workspace có agent riêng.
        String other = JsonPath.<List<String>>read(get("/api/agents", login()).getBody(), "$[?(@.id != 'coding')].id").getFirst();
        assertThat(link(other, conn, "alice@corp.test", login()).getStatusCode().value()).isEqualTo(409);
        assertThat(link(other, conn, "nobody@corp.test", login()).getStatusCode().value()).isEqualTo(404);

        UUID memberId = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES ('people-member@x.com', 'x', 'm') RETURNING id")
                .query(UUID.class).single();
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) SELECT workspace_id, ?, 'member' FROM workspace_members LIMIT 1")
                .param(memberId).update();
        String member = tokens.issue(memberId).token();
        assertThat(link(other, conn, "bob@corp.test", member).getStatusCode().value()).isEqualTo(403);
        assertThat(get("/api/agents/coding/person", member).getStatusCode().value()).isEqualTo(403);
    }

    @Test void consentNeedsTheRightMicrosoftAccount() {
        String token = consentToken(link("coding", connection(), "alice@corp.test", login()));
        var peek = get("/api/people/consent/" + token, null);
        assertThat(peek.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<String>read(peek.getBody(), "$.personName")).isEqualTo("Alice");
        assertThat(JsonPath.<List<String>>read(peek.getBody(), "$.actions")).containsExactly("accept", "revoke");
        assertThat(peek.getBody()).contains("Không dùng để đo năng suất");

        stub.signInObject = "cccccccc-0000-0000-0000-000000000003";
        assertThat(signIn(token, "accept", true)).isEqualTo("https://office.test/#/consent/" + token + "?result=wrong_account");
        assertThat(consent("coding")).isEqualTo("pending");

        stub.signInObject = ALICE;
        stub.signInTenant = "22222222-2222-2222-2222-222222222222";
        assertThat(signIn(token, "accept", true)).endsWith("?result=wrong_account");

        stub.signInTenant = TENANT;
        assertThat(signIn(token, "accept", false)).endsWith("?result=session_mismatch");
        assertThat(consent("coding")).isEqualTo("pending");

        assertThat(signIn(token, "accept", true)).endsWith("?result=accepted");
        assertThat(consent("coding")).isEqualTo("accepted");
        assertThat(stub.lastVerifier).isNotBlank();
        // Đã đồng ý thì không "đồng ý" lần nữa.
        assertThat(get("/api/people/consent/" + token + "/start?action=accept", null).getStatusCode().value()).isEqualTo(409);
    }

    @Test void pauseResumeRevokeByThePersonClearsStatus() {
        String token = consentToken(link("coding", connection(), "alice@corp.test", login()));
        assertThat(signIn(token, "accept", true)).endsWith("?result=accepted");
        UUID agentId = db.sql("SELECT id FROM agents WHERE slug = 'coding'").query(UUID.class).single();
        db.sql("INSERT INTO person_status (agent_id, availability) VALUES (?, 'busy')").param(agentId).update();

        assertThat(signIn(token, "pause", true)).endsWith("?result=paused");
        assertThat(db.sql("SELECT count(*) FROM person_status").query(Integer.class).single()).isZero();
        assertThat(signIn(token, "resume", true)).endsWith("?result=accepted");
        assertThat(signIn(token, "revoke", true)).endsWith("?result=revoked");
        assertThat(consent("coding")).isEqualTo("revoked");
        assertThat(JsonPath.<List<String>>read(get("/api/people/consent/" + token, null).getBody(), "$.actions")).isEmpty();

        // Owner không có đường đặt consent: tạo lại link chỉ khi còn pending.
        assertThat(post("/api/agents/coding/person/consent-link", Map.of(), login()).getStatusCode().value()).isEqualTo(409);
    }

    @Test void expiredLinkIsGoneAndRenewable() {
        String token = consentToken(link("coding", connection(), "alice@corp.test", login()));
        db.sql("UPDATE person_links SET consent_expires_at = now() - interval '1 minute'").update();
        assertThat(get("/api/people/consent/" + token, null).getStatusCode().value()).isEqualTo(410);

        var renewed = post("/api/agents/coding/person/consent-link", Map.of(), login());
        assertThat(renewed.getStatusCode().value()).isEqualTo(200);
        String fresh = consentToken(renewed);
        assertThat(get("/api/people/consent/" + token, null).getStatusCode().value()).isEqualTo(404);
        assertThat(get("/api/people/consent/" + fresh, null).getStatusCode().value()).isEqualTo(200);
    }

    @Test void unlinkDeletesEverything() {
        String token = consentToken(link("coding", connection(), "alice@corp.test", login()));
        signIn(token, "accept", true);
        UUID agentId = db.sql("SELECT id FROM agents WHERE slug = 'coding'").query(UUID.class).single();
        db.sql("INSERT INTO person_status (agent_id, availability) VALUES (?, 'available')").param(agentId).update();
        assertThat(exchange(HttpMethod.DELETE, "/api/agents/coding/person", null, login(), null).getStatusCode().value()).isEqualTo(204);
        assertThat(db.sql("SELECT count(*) FROM person_status").query(Integer.class).single()).isZero();
        assertThat(get("/api/people/consent/" + token, null).getStatusCode().value()).isEqualTo(404);
        assertThat(get("/api/agents/coding/person", login()).getStatusCode().value()).isEqualTo(404);
    }

    @Test void forgedStateIsRejected() {
        var res = get("/api/people/consent/callback?code=x&state=not-a-real-state", null);
        assertThat(res.getStatusCode().value()).isEqualTo(400);
    }

    private String accepted(String agent, String email) {
        String token = consentToken(link(agent, connection(), email, login()));
        assertThat(signIn(token, "accept", true)).endsWith("?result=accepted");
        return token;
    }

    private Map<String, Object> status(String agent) {
        return db.sql("""
                SELECT s.availability, s.busy_until, s.next_busy_at FROM person_status s JOIN agents a ON a.id = s.agent_id
                WHERE a.slug = ?""").param(agent).query().listOfRows().stream().findFirst().orElse(null);
    }

    @Test void pollerNormalizesPresenceAndCalendar() {
        String token = accepted("coding", "alice@corp.test");
        var now = java.time.Instant.parse("2026-12-13T09:00:00Z");
        stub.presence = Map.of(ALICE, new MicrosoftGateway.Presence("InAMeeting", "InAMeeting", false));
        stub.calendar = Map.of("alice@corp.test", List.of(
                new MicrosoftGateway.BusySlot("busy", now.minusSeconds(600), now.plusSeconds(1800)),
                new MicrosoftGateway.BusySlot("busy", now.plusSeconds(7200), now.plusSeconds(9000))));
        poller.pollAt(now);
        var s = status("coding");
        assertThat(s.get("availability")).isEqualTo("in_meeting");
        assertThat(((java.sql.Timestamp) s.get("busy_until")).toInstant()).isEqualTo(now.plusSeconds(1800));
        assertThat(((java.sql.Timestamp) s.get("next_busy_at")).toInstant()).isEqualTo(now.plusSeconds(7200));

        var list = get("/api/people/status", login());
        assertThat(JsonPath.<String>read(list.getBody(), "$[0].agentId")).isEqualTo("coding");
        assertThat(JsonPath.<String>read(list.getBody(), "$[0].availability")).isEqualTo("in_meeting");

        // Lượt kế (chưa tới 5 phút): không gọi lịch lại, giữ giờ bận cũ còn hiệu lực.
        int calls = stub.calendarCalls.get();
        stub.presence = Map.of(ALICE, new MicrosoftGateway.Presence("Available", "Available", false));
        poller.pollAt(now.plusSeconds(60));
        assertThat(stub.calendarCalls.get()).isEqualTo(calls);
        assertThat(status("coding").get("availability")).isEqualTo("available");
        assertThat(status("coding").get("busy_until")).isNotNull();

        // Graph lỗi → không rõ, không giữ trạng thái cũ.
        stub.presenceDown = true;
        poller.pollAt(now.plusSeconds(120));
        assertThat(status("coding").get("availability")).isEqualTo("unknown");

        // Tạm dừng: poller không ghi lại.
        stub.presenceDown = false;
        assertThat(signIn(token, "pause", true)).endsWith("?result=paused");
        poller.pollAt(now.plusSeconds(180));
        assertThat(status("coding")).isNull();
        assertThat(JsonPath.<List<Object>>read(get("/api/people/status", login()).getBody(), "$")).isEmpty();
    }

    @Test void fakeProviderIsManualAndSkippedByPoller() {
        var conn = post("/api/connections", Map.of("kind", "microsoft", "name", "Demo", "token", "-", "fake", true), login());
        assertThat(conn.getStatusCode().value()).isEqualTo(201);
        UUID id = UUID.fromString(JsonPath.read(conn.getBody(), "$.id"));
        var linked = link("coding", id, "demo.person@example.com", login());
        assertThat(JsonPath.<String>read(linked.getBody(), "$.link.consent")).isEqualTo("accepted");

        var put = exchange(HttpMethod.PUT, "/api/agents/coding/person/fake-status",
                Map.of("availability", "dnd", "busyUntil", "2026-12-13T10:00:00Z"), login(), null);
        assertThat(put.getStatusCode().value()).isEqualTo(204);
        assertThat(status("coding").get("availability")).isEqualTo("dnd");
        assertThat(exchange(HttpMethod.PUT, "/api/agents/coding/person/fake-status", Map.of("availability", "nap"), login(), null)
                .getStatusCode().value()).isEqualTo(400);

        int calls = stub.presenceCalls.get();
        poller.pollAt(java.time.Instant.now());
        assertThat(stub.presenceCalls.get()).isEqualTo(calls);
        assertThat(status("coding").get("availability")).isEqualTo("dnd");
    }

    @Test void fakeStatusRefusedForRealConnection() {
        accepted("coding", "alice@corp.test");
        assertThat(exchange(HttpMethod.PUT, "/api/agents/coding/person/fake-status", Map.of("availability", "busy"), login(), null)
                .getStatusCode().value()).isEqualTo(409);
    }
}
