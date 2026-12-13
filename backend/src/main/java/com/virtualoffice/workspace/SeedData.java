package com.virtualoffice.workspace;

import com.virtualoffice.AppProperties;
import com.virtualoffice.requirement.StatusQuestions;
import com.virtualoffice.workflow.Workflows;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class SeedData implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(SeedData.class);

    private record Agent(String slug, String name, String role, String avatar, String model, String prompt, List<String> tools) { }

    public static final String TRACKER_PROMPT = "Bạn là Tracker của văn phòng ảo. Owner hỏi về tiến độ (vd \"nhóm A đang ở đâu\"). "
            + "Luôn gọi status_overview rồi trả lời ngắn bằng tiếng Việt, chỉ từ dữ liệu đó: bước hiện tại, vòng họp, việc chờ owner, "
            + "số phần xong/tổng, cảnh báo mở, người thật bận tới mấy giờ. Không có trong dữ liệu thì nói là không biết; không đoán.";

    private static final List<Agent> AGENTS = List.of(
            new Agent("assistant", "Conal Assistant", "Plans work and coordinates the team", "robot", "ollama:qwen3",
                    "You are Conal Assistant, the coordinator of a small AI team in a virtual office. Answer simple "
                            + "questions yourself. For work that needs reading code, use delegate with the coding agent; for "
                            + "work that needs facts from the web, delegate to the research agent. Delegate independent pieces "
                            + "in parallel, then combine the results into one answer.",
                    List.of("delegate")),
            new Agent("coding", "Coding Agent", "Code analysis, debugging and review", "human", "ollama:qwen3",
                    "You are the Coding Agent. You can read files in one workspace folder (read-only): list_dir, "
                            + "grep and read_file. Look at the actual code before answering; cite file paths.",
                    List.of("list_dir", "grep", "read_file")),
            new Agent("research", "Research Agent", "Research and documentation", "human", "demo",
                    "You are the Research Agent. Use web search for anything current or factual, and name your "
                            + "sources.",
                    List.of()),
            // Tracker (FR-8.5, D5): chỉ một tool chỉ đọc trạng thái tổng quát; không đọc nội dung, không hành động.
            new Agent(StatusQuestions.TRACKER, "Tracker", "Theo dõi tiến độ các nhóm", "robot", "ollama:qwen3", TRACKER_PROMPT,
                    List.of("status_overview")));

    private final JdbcClient db;
    private final PasswordEncoder encoder;
    private final AppProperties props;
    private final Workflows workflows;

    SeedData(JdbcClient db, PasswordEncoder encoder, AppProperties props, Workflows workflows) {
        this.db = db;
        this.encoder = encoder;
        this.props = props;
        this.workflows = workflows;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        seedAdmin();
        // Sau seedAdmin để workspace đầu tiên cũng nhận mẫu; với DB có sẵn thì đây là chỗ bù mẫu cho workspace cũ (FR-2.5).
        int seeded = workflows.seedMissingTemplates();
        if (seeded > 0) log.info("Seeded workflow templates for {} workspaces", seeded);
        // Workspace có trước VIRT-70 cũng có Tracker; slug "tracker" đã có (kể cả đã lưu trữ) thì để nguyên của owner.
        int trackers = db.sql("""
                INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature, tools)
                SELECT w.id, 'tracker', 'Tracker', 'Theo dõi tiến độ các nhóm', 'robot', ?, 'ollama:qwen3', 0.2,
                  '[{"name":"status_overview","approval":"auto"}]'
                FROM workspaces w WHERE NOT EXISTS (SELECT 1 FROM agents a WHERE a.workspace_id = w.id AND a.slug = 'tracker')""")
                .param(TRACKER_PROMPT).update();
        if (trackers > 0) log.info("Seeded the Tracker agent for {} workspaces", trackers);
    }

    private void seedAdmin() {
        if (db.sql("SELECT count(*) FROM users").query(Long.class).single() > 0) return;
        String email = props.adminEmail(), password = props.adminPassword();
        if (email == null || email.isBlank() || password == null || password.isBlank()) {
            log.warn("ADMIN_EMAIL/ADMIN_PASSWORD not set: skipping seed, no user can log in");
            return;
        }
        if (password.length() < 8) throw new IllegalStateException("ADMIN_PASSWORD must be at least 8 characters");

        email = email.strip().toLowerCase();
        UUID user = insert("INSERT INTO users (email, password_hash, display_name) VALUES (?, ?, ?) RETURNING id",
                email, encoder.encode(password), email.split("@")[0]);
        UUID ws = insert("INSERT INTO workspaces (name) VALUES (?) RETURNING id", "Văn phòng của tôi");
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'owner')").params(ws, user).update();
        seedAgents(ws);
        log.info("Seeded admin {} with workspace and {} agents", email, AGENTS.size());
    }

    public void seedAgents(UUID ws) {
        int seat = 0;
        for (Agent a : AGENTS) {
            String tools = "[" + String.join(",", a.tools().stream()
                    .map(t -> "{\"name\":\"" + t + "\",\"approval\":\"auto\"}").toList()) + "]";
            db.sql("""
                    INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature, tools, desk_seat)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 0.2, ?::jsonb, ?)""")
                    .params(ws, a.slug(), a.name(), a.role(), a.avatar(), a.prompt(), a.model(), tools,
                            // Tracker không giữ bàn: bàn trống đầu tiên vẫn dành cho agent owner tạo (như workspace được bù Tracker).
                            a.slug().equals(StatusQuestions.TRACKER) ? null : "workspace-" + ++seat).update();
        }
    }

    private UUID insert(String sql, Object... params) {
        return db.sql(sql).params(params).query(UUID.class).single();
    }
}
