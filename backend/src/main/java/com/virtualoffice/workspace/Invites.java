package com.virtualoffice.workspace;

import com.virtualoffice.auth.TokenService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class Invites {
    public record InvitePeek(String workspaceName, String email, boolean existingUser) { }

    public record AcceptInput(String displayName, String password) { }

    public record Accepted(String token, java.time.Instant expiresAt, UUID workspaceId) { }

    private record Row(UUID id, UUID workspaceId, String workspaceName, String email, String role, boolean usable) { }

    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcClient db;
    private final PasswordEncoder encoder;
    private final TokenService tokens;

    Invites(JdbcClient db, PasswordEncoder encoder, TokenService tokens) {
        this.db = db;
        this.encoder = encoder;
        this.tokens = tokens;
    }

    public String create(UUID ws, UUID inviterId, String email, String role) {
        email = email.strip().toLowerCase();
        boolean already = db.sql("""
                SELECT EXISTS (SELECT 1 FROM workspace_members m JOIN users u ON u.id = m.user_id
                               WHERE m.workspace_id = ? AND u.email = ?)""").params(ws, email).query(Boolean.class).single();
        if (already) throw new ResponseStatusException(HttpStatus.CONFLICT, "Người này đã là thành viên");
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        db.sql("""
                INSERT INTO invites (workspace_id, email, role, token_hash, invited_by, expires_at)
                VALUES (?, ?, ?, ?, ?, now() + interval '7 days')""")
                .params(ws, email, role, hash(token), inviterId).update();
        return "/#/invite/" + token;
    }

    public InvitePeek peek(String token) {
        var r = usable(token);
        return new InvitePeek(r.workspaceName(), r.email(), userId(r.email()) != null);
    }

    @Transactional
    public Accepted accept(String token, AcceptInput in) {
        var r = find(token);
        if (in == null || in.password() == null || in.password().isBlank())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Cần mật khẩu");
        boolean claimed = db.sql("""
                UPDATE invites SET accepted_at = now() WHERE id = ? AND accepted_at IS NULL AND expires_at > now()
                AND EXISTS (SELECT 1 FROM workspace_members m WHERE m.workspace_id = invites.workspace_id
                            AND m.user_id = invites.invited_by AND m.role = 'owner')""")
                .param(r.id()).update() == 1;
        if (!claimed) throw gone();
        UUID userId = userId(r.email());
        if (userId == null) {
            if (in.displayName() == null || in.displayName().isBlank() || in.password().length() < 8)
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Cần tên hiển thị và mật khẩu từ 8 ký tự");
            try {
                userId = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES (?, ?, ?) RETURNING id")
                        .params(r.email(), encoder.encode(in.password()), in.displayName().strip()).query(UUID.class).single();
            } catch (DuplicateKeyException e) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Email đã có tài khoản, đăng nhập rồi nhận lời mời");
            }
        } else {
            String stored = db.sql("SELECT password_hash FROM users WHERE id = ?").param(userId).query(String.class).single();
            if (!encoder.matches(in.password(), stored))
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sai mật khẩu");
        }
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, ?) ON CONFLICT DO NOTHING")
                .params(r.workspaceId(), userId, r.role()).update();
        var t = tokens.issue(userId);
        return new Accepted(t.token(), t.expiresAt(), r.workspaceId());
    }

    private UUID userId(String email) {
        return db.sql("SELECT id FROM users WHERE email = ?").param(email).query(UUID.class).optional().orElse(null);
    }

    private Row find(String token) {
        return db.sql("""
                SELECT i.id, i.workspace_id, w.name AS workspace_name, i.email, i.role,
                       (i.accepted_at IS NULL AND i.expires_at > now()) AS usable
                FROM invites i JOIN workspaces w ON w.id = i.workspace_id WHERE i.token_hash = ?""")
                .param(hash(token)).query(Row.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Lời mời không tồn tại"));
    }

    private Row usable(String token) {
        var r = find(token);
        if (!r.usable()) throw gone();
        return r;
    }

    private static ResponseStatusException gone() {
        return new ResponseStatusException(HttpStatus.GONE, "Lời mời đã hết hạn hoặc đã được dùng");
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
