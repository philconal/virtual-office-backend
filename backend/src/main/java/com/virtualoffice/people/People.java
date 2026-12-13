package com.virtualoffice.people;

import com.virtualoffice.connection.Connections;
import com.virtualoffice.connection.Crypto;
import com.virtualoffice.connection.MicrosoftGateway;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Liên kết agent với người thật (Microsoft 365) và luồng đồng ý của chính người đó (FR-11.1–11.4, 11.10). */
@Service
public class People {
    public record LinkView(UUID agentId, UUID connectionId, String email, String displayName, String consent,
            OffsetDateTime consentedAt, OffsetDateTime linkExpiresAt) { }

    public record Linked(String consentUrl, LinkView link) { }

    public record ConsentPeek(String workspaceName, String agentName, String personName, String consent,
            List<String> reads, List<String> neverReads, List<String> actions) { }

    /** Bước 1 của đăng nhập: URL Microsoft + giá trị đặt vào cookie trình duyệt để chống CSRF ở callback. */
    public record Start(String authorizeUrl, String browserBinding) { }

    public record Finished(String consentToken, String result) { }

    private record LinkRow(UUID agentId, UUID workspaceId, UUID connectionId, String aadObjectId, String consent,
            boolean expired) { }

    private record PeekNames(String workspaceName, String agentName, String personName) { }

    private record FlowState(String token, String action, String nonce, String verifier, String binding, long exp) { }

    static final List<String> READS = List.of(
            "Trạng thái sẵn sàng trên Teams (sẵn sàng, bận, đang họp, không làm phiền, vắng, ngoại tuyến)",
            "Giờ bắt đầu và kết thúc các khoảng bận trong lịch Outlook 8 giờ tới");
    static final List<String> NEVER_READS = List.of(
            "Tiêu đề, nội dung, người dự hay địa điểm cuộc họp",
            "Tin nhắn, email, file",
            "Lịch sử trạng thái: chỉ giữ trạng thái hiện tại, xoá khi tạm dừng, rút lại hoặc gỡ liên kết",
            "Không dùng để đo năng suất");

    // Chuyển trạng thái người đó được làm; owner không có đường nào để đặt consent (FR-11.4).
    private static final Map<String, Map<String, String>> TRANSITIONS = Map.of(
            "accept", Map.of("pending", "accepted"),
            "pause", Map.of("accepted", "paused"),
            "resume", Map.of("paused", "accepted"),
            "revoke", Map.of("accepted", "revoked", "paused", "revoked", "pending", "revoked"));

    private static final long FLOW_SECONDS = 600;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Logger log = LoggerFactory.getLogger(People.class);

    private final JdbcClient db;
    private final Connections connections;
    private final MicrosoftGateway microsoft;
    private final Crypto crypto;
    private final JsonMapper json;
    private final PersonStatuses statuses;

    People(JdbcClient db, Connections connections, MicrosoftGateway microsoft, Crypto crypto, JsonMapper json,
            PersonStatuses statuses) {
        this.db = db;
        this.connections = connections;
        this.microsoft = microsoft;
        this.crypto = crypto;
        this.json = json;
        this.statuses = statuses;
    }

    public Linked link(UUID workspaceId, UUID userId, String agentSlug, UUID connectionId, String email) {
        UUID agentId = agentId(workspaceId, agentSlug);
        var app = connections.microsoftApp(workspaceId, connectionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Không tìm thấy kết nối Microsoft"));
        MicrosoftGateway.DirectoryUser person;
        try {
            person = app.fake() ? fakeUser(email.strip().toLowerCase())
                    : microsoft.findUser(app, email.strip().toLowerCase()).orElse(null);
        } catch (RuntimeException e) {
            log.warn("Microsoft directory lookup failed: {}", e.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Không tra được danh bạ Microsoft");
        }
        if (person == null || person.objectId() == null)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Không tìm thấy người này trong danh bạ công ty");
        String token = randomToken();
        try {
            db.sql("""
                    INSERT INTO person_links (agent_id, workspace_id, connection_id, aad_object_id, email, display_name,
                                              consent_token_hash, consent_expires_at, created_by)
                    VALUES (?, ?, ?, ?, ?, ?, ?, now() + interval '7 days', ?)""")
                    .params(agentId, workspaceId, connectionId, person.objectId(),
                            person.email() == null ? email.strip().toLowerCase() : person.email(),
                            person.displayName() == null ? email.strip() : person.displayName(), hash(token), userId)
                    .update();
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Agent đã liên kết người thật, hoặc người này đã liên kết với agent khác");
        }
        // Provider giả (demo, chỉ bật ở dev): không có ai để đăng nhập Microsoft, coi như đã đồng ý.
        if (app.fake())
            db.sql("UPDATE person_links SET consent = 'accepted', consented_at = now() WHERE agent_id = ?").param(agentId).update();
        return new Linked(consentUrl(token), get(workspaceId, agentSlug));
    }

    /** Đổi trạng thái tay cho người thật của provider giả (FR-11.11). */
    public void setFakeStatus(UUID workspaceId, String agentSlug, String availability, java.time.Instant busyUntil) {
        UUID agentId = agentId(workspaceId, agentSlug);
        var link = get(workspaceId, agentSlug);
        var app = connections.microsoftApp(workspaceId, link.connectionId()).orElse(null);
        if (app == null || !app.fake())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Chỉ đổi tay được với kết nối Microsoft giả");
        if (!PersonStatusMapper.STATUSES.contains(availability))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Trạng thái không hợp lệ");
        if (!statuses.set(workspaceId, agentId, availability, null, busyUntil, null))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Người này chưa đồng ý");
    }

    private static MicrosoftGateway.DirectoryUser fakeUser(String email) {
        return new MicrosoftGateway.DirectoryUser("fake:" + email, email, email.substring(0, Math.max(1, email.indexOf('@'))));
    }

    /** Link mới khi link cũ hết hạn hoặc bị mất; chỉ khi còn pending, không đổi trạng thái đồng ý. */
    public String renewLink(UUID workspaceId, String agentSlug) {
        UUID agentId = agentId(workspaceId, agentSlug);
        String token = randomToken();
        int n = db.sql("""
                UPDATE person_links SET consent_token_hash = ?, consent_expires_at = now() + interval '7 days'
                WHERE agent_id = ? AND workspace_id = ? AND consent = 'pending'""")
                .params(hash(token), agentId, workspaceId).update();
        if (n == 0) {
            get(workspaceId, agentSlug);
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Chỉ tạo lại link khi người đó chưa đồng ý");
        }
        return consentUrl(token);
    }

    public LinkView get(UUID workspaceId, String agentSlug) {
        UUID agentId = agentId(workspaceId, agentSlug);
        return db.sql("""
                SELECT agent_id, connection_id, email, display_name, consent, consented_at,
                       CASE WHEN consent = 'pending' THEN consent_expires_at END AS link_expires_at
                FROM person_links WHERE agent_id = ? AND workspace_id = ?""")
                .params(agentId, workspaceId).query(LinkView.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Agent chưa liên kết người thật"));
    }

    /** Gỡ liên kết: person_status xoá theo (cascade), không giữ gì (FR-11.10). */
    public void unlink(UUID workspaceId, String agentSlug) {
        UUID agentId = agentId(workspaceId, agentSlug);
        if (db.sql("DELETE FROM person_links WHERE agent_id = ? AND workspace_id = ?").params(agentId, workspaceId).update() == 0)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Agent chưa liên kết người thật");
        statuses.cleared(workspaceId, agentId);
    }

    public ConsentPeek peek(String token) {
        var r = byToken(token);
        var n = db.sql("""
                SELECT w.name AS workspace_name, a.name AS agent_name, p.display_name AS person_name
                FROM person_links p JOIN workspaces w ON w.id = p.workspace_id JOIN agents a ON a.id = p.agent_id
                WHERE p.agent_id = ?""").param(r.agentId()).query(PeekNames.class).single();
        return new ConsentPeek(n.workspaceName(), n.agentName(), n.personName(), r.consent(), READS, NEVER_READS,
                TRANSITIONS.entrySet().stream().filter(e -> e.getValue().containsKey(r.consent())).map(Map.Entry::getKey)
                        .sorted().toList());
    }

    public Start start(String token, String action, String redirectUri) {
        var r = byToken(token);
        if (!TRANSITIONS.getOrDefault(action, Map.of()).containsKey(r.consent()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Thao tác không hợp lệ với trạng thái hiện tại");
        var app = app(r);
        String verifier = randomToken();
        String binding = randomToken();
        var flow = new FlowState(token, action, randomToken(), verifier, hash(binding),
                Instant.now().getEpochSecond() + FLOW_SECONDS);
        String state = Base64.getUrlEncoder().withoutPadding().encodeToString(crypto.encrypt(json.writeValueAsString(flow)));
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(verifier));
        return new Start(microsoft.authorizeUrl(app, redirectUri, state, flow.nonce(), challenge), binding);
    }

    /**
     * Bước 2: đổi code lấy id_token, chỉ đổi trạng thái khi đúng người (tid + oid khớp). Trả token đồng ý (để quay lại
     * trang) và kết quả; lỗi đã biết không ném mà trả result để trang hiện câu rõ ràng.
     */
    @Transactional
    public Finished finish(String state, String code, String browserBinding, String redirectUri) {
        FlowState flow;
        try {
            flow = json.readValue(crypto.decrypt(Base64.getUrlDecoder().decode(state)), FlowState.class);
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Phiên đăng nhập không hợp lệ");
        }
        if (flow.exp() < Instant.now().getEpochSecond()) return new Finished(flow.token(), "expired");
        if (browserBinding == null || !MessageDigest.isEqual(hash(browserBinding).getBytes(StandardCharsets.UTF_8),
                flow.binding().getBytes(StandardCharsets.UTF_8)))
            return new Finished(flow.token(), "session_mismatch");
        if (code == null || code.isBlank()) return new Finished(flow.token(), "cancelled");
        var r = byToken(flow.token());
        var app = app(r);
        MicrosoftGateway.SignedIn who;
        try {
            who = microsoft.redeem(app, code, redirectUri, flow.verifier());
        } catch (RuntimeException e) {
            log.warn("Microsoft sign-in redeem failed: {}", e.getClass().getSimpleName());
            return new Finished(flow.token(), "signin_failed");
        }
        if (!flow.nonce().equals(who.nonce())) return new Finished(flow.token(), "signin_failed");
        if (!app.tenantId().equalsIgnoreCase(String.valueOf(who.tenantId()))
                || !r.aadObjectId().equalsIgnoreCase(String.valueOf(who.objectId())))
            return new Finished(flow.token(), "wrong_account");
        String from = r.consent();
        String to = TRANSITIONS.getOrDefault(flow.action(), Map.of()).get(from);
        if (to == null) return new Finished(flow.token(), "conflict");
        // Cập nhật có điều kiện: hai tab cùng bấm thì chỉ một lần thắng; link pending hết hạn không đồng ý được.
        int n = db.sql("""
                UPDATE person_links SET consent = :to,
                       consented_at = CASE WHEN :to = 'accepted' THEN now() ELSE consented_at END
                WHERE agent_id = :a AND consent = :from AND (consent <> 'pending' OR consent_expires_at > now())""")
                .param("to", to).param("a", r.agentId()).param("from", from).update();
        if (n == 0) return new Finished(flow.token(), "conflict");
        if (!to.equals("accepted")) {
            db.sql("DELETE FROM person_status WHERE agent_id = ?").param(r.agentId()).update();
            statuses.cleared(r.workspaceId(), r.agentId());
        }
        return new Finished(flow.token(), to);
    }

    private MicrosoftGateway.App app(LinkRow r) {
        return connections.microsoftApp(r.workspaceId(), r.connectionId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.GONE, "Kết nối Microsoft đã bị gỡ"));
    }

    private LinkRow byToken(String token) {
        var r = db.sql("""
                SELECT agent_id, workspace_id, connection_id, aad_object_id, consent,
                       (consent = 'pending' AND consent_expires_at <= now()) AS expired
                FROM person_links WHERE consent_token_hash = ?""")
                .param(hash(token)).query(LinkRow.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Link đồng ý không tồn tại"));
        if (r.expired()) throw new ResponseStatusException(HttpStatus.GONE, "Link đồng ý đã hết hạn, nhờ owner gửi link mới");
        return r;
    }

    private UUID agentId(UUID workspaceId, String slug) {
        return db.sql("SELECT id FROM agents WHERE workspace_id = ? AND slug = ? AND archived_at IS NULL")
                .params(workspaceId, slug).query(UUID.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Không tìm thấy agent"));
    }

    private static String consentUrl(String token) {
        return "/#/consent/" + token;
    }

    private static String randomToken() {
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    static String hash(String s) {
        return HexFormat.of().formatHex(sha256(s));
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
