package com.virtualoffice.requirement;

import com.virtualoffice.agent.Agents;
import com.virtualoffice.execution.ExecutionQueue;
import com.virtualoffice.meeting.Meetings;
import com.virtualoffice.task.Tasks;
import com.virtualoffice.team.Teams;
import com.virtualoffice.telegram.Telegram;
import com.virtualoffice.workflow.WorkflowSteps;
import com.virtualoffice.workflow.WorkflowSteps.Step;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Máy trạng thái của yêu cầu (thiết kế D1, D2; FR-3.5, NFR-1). Mọi chuyển trạng thái đi qua {@link #drive}: khoá dòng yêu cầu,
 * xem bước hiện tại đang ở đâu rồi làm đúng một việc kế tiếp. Không giữ gì trong bộ nhớ, nên gọi lại bao nhiêu lần, từ instance
 * nào, sau restart lúc nào cũng ra cùng kết quả: đó là lý do sự kiện task xong và job quét chỉ cần "gọi drive", không cần biết
 * chuyện gì đã xảy ra trước đó.
 *
 * <p>Thêm loại bước (các task sau): thêm schema vào {@link #OUTPUT_SCHEMAS} nếu bước có task điều phối, một nhánh trong
 * {@link #start} (tạo task bằng {@link #coordinate} hoặc việc khác) và một nhánh trong {@link #apply} (dùng kết quả đã kiểm
 * schema rồi {@link #advance}). Loại không có nhánh thì yêu cầu bị chặn kèm lý do, không bao giờ bị bỏ qua.
 */
@Service
public class RequirementEngine {
    /**
     * Schema đầu ra theo tên (D2): khoá bắt buộc → kiểu sau khi Jackson đọc JSON (String, Number, Boolean, List, Map).
     * Tên đi vào snapshot task ({@code outputSchema}); worker giữ bản JSON Schema đầy đủ cùng tên, Spring kiểm lại ở đây.
     * Kiểm ít mà chắc (object + khoá bắt buộc đúng kiểu) thay vì kéo thêm thư viện JSON Schema.
     */
    static final Map<String, Map<String, Class<?>>> OUTPUT_SCHEMAS = Map.of(
            // Bước giả chỉ để chạy thử bộ máy; WorkflowSteps không nhận "noop" nên API không tạo được quy trình có nó.
            "noop", Map.of("ok", Boolean.class),
            "clarify", Map.of("questions", List.class, "ready", Boolean.class),
            // architecture được phép null (plan không kỹ thuật) nên không kiểm kiểu ở đây, chỉ worker kiểm (thiết kế 11.1).
            "plan", Map.of("summary", String.class, "details", String.class, "branches", List.class, "tasks", List.class),
            "meeting_turn", Map.of("text", String.class),
            "meeting_close", Map.of("summary", String.class, "decisions", List.class, "needMoreRounds", Boolean.class));

    /** Kết quả {@link #answer}: không ném lỗi, vì handler Telegram gọi trong transaction của update (lỗi = mất cả tin trả lời). */
    public enum Answer { OK, NOT_WAITING, NOT_FOUND }

    private static final Pattern FENCE = Pattern.compile("```(?:json)?\\s*(.*?)```", Pattern.DOTALL);
    private static final TypeReference<List<Step>> STEPS = new TypeReference<>() { };
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() { };
    private static final Logger log = LoggerFactory.getLogger(RequirementEngine.class);

    /**
     * {@code kind}: loại task điều phối đang chờ khi một bước có nhiều loại (họp: "turn" hoặc "close"); {@code round}: số lần
     * bước làm rõ hiện tại đã hỏi owner (step_state.round).
     */
    private record Current(UUID id, UUID workspaceId, UUID teamId, String status, String title, String body, int stepIndex,
            List<Step> steps, UUID taskId, String kind, String leader, boolean leaderActive, int round, Map<String, Object> state) {
        Step step() {
            return steps.get(stepIndex);
        }
    }

    private final JdbcClient db;
    private final JsonMapper json;
    private final Tasks tasks;
    private final ExecutionQueue queue;
    private final Teams teams;
    private final Agents agents;
    private final Meetings meetings;
    private final Telegram telegram;
    private final TransactionTemplate tx;
    // Link "xem plan đầy đủ" trong tin Telegram; trống thì tin không có link (dev chưa cấu hình APP_WEB_URL).
    private final String webUrl;

    RequirementEngine(JdbcClient db, JsonMapper json, Tasks tasks, ExecutionQueue queue, Teams teams, Agents agents,
            Meetings meetings, Telegram telegram, PlatformTransactionManager tm, @Value("${app.web-url:}") String webUrl) {
        this.webUrl = webUrl.endsWith("/") ? webUrl.substring(0, webUrl.length() - 1) : webUrl;
        this.db = db;
        this.json = json;
        this.tasks = tasks;
        this.queue = queue;
        this.teams = teams;
        this.agents = agents;
        this.meetings = meetings;
        this.telegram = telegram;
        this.tx = new TransactionTemplate(tm);
        // Người nghe sự kiện chạy sau commit của transaction ghi kết quả: phải mở transaction mới, không dùng lại cái đã xong.
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Task của yêu cầu vừa xong/lỗi/huỷ: đẩy yêu cầu đi tiếp. Lỗi ở đây chỉ ghi log, job quét chạy lại sau ≤ 1 phút. */
    @TransactionalEventListener
    public void onTaskFinished(ExecutionQueue.TaskFinished e) {
        redrive(() -> db.sql("SELECT requirement_id FROM tasks WHERE id = ? AND requirement_id IS NOT NULL")
                .param(e.taskId()).query(UUID.class).optional().ifPresent(this::drive));
    }

    /**
     * Bù cho mọi đường lỡ: backend sập sau khi task xong mà trước khi drive chạy, sự kiện bị mất, lỗi tạm lúc tạo task.
     * Chỉ xét yêu cầu đang chạy không còn task nào chưa xong; drive tự bỏ qua cái không có việc gì để làm.
     */
    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void sweep() {
        for (UUID id : db.sql("""
                SELECT r.id FROM requirements r
                WHERE r.status = 'active' AND NOT EXISTS (SELECT 1 FROM tasks t WHERE t.requirement_id = r.id AND t.finished_at IS NULL)""")
                .query(UUID.class).list())
            redrive(() -> drive(id));
    }

    private void redrive(Runnable work) {
        try {
            tx.executeWithoutResult(s -> work.run());
        } catch (RuntimeException ex) {
            log.warn("Requirement drive failed, the sweep will retry", ex);
        }
    }

    /** Đọc và khoá dòng yêu cầu tới hết transaction; mọi chuyển trạng thái bắt đầu ở đây. */
    private java.util.Optional<Current> lock(UUID requirementId, UUID workspaceId) {
        return db.sql("""
                SELECT r.id, r.workspace_id, r.team_id, r.status, r.title, r.body, r.step_index, r.step_state->>'taskId' AS task_id,
                  r.step_state->>'kind' AS kind, CAST(v.steps AS text) AS steps, l.slug AS leader, l.archived_at IS NULL AS leader_active,
                  coalesce((r.step_state->>'round')::int, 0) AS round, CAST(r.step_state AS text) AS state
                FROM requirements r JOIN workflow_versions v ON v.id = r.workflow_version_id
                JOIN teams t ON t.id = r.team_id JOIN agents l ON l.id = t.leader_agent_id
                WHERE r.id = :id AND (CAST(:w AS uuid) IS NULL OR r.workspace_id = :w) FOR UPDATE OF r""")
                .param("id", requirementId).param("w", workspaceId)
                .query((rs, n) -> new Current(rs.getObject("id", UUID.class), rs.getObject("workspace_id", UUID.class),
                        rs.getObject("team_id", UUID.class), rs.getString("status"), rs.getString("title"), rs.getString("body"),
                        rs.getInt("step_index"), json.readValue(rs.getString("steps"), STEPS),
                        rs.getString("task_id") == null ? null : UUID.fromString(rs.getString("task_id")), rs.getString("kind"),
                        rs.getString("leader"), rs.getBoolean("leader_active"), rs.getInt("round"),
                        json.readValue(rs.getString("state"), MAP)))
                .optional();
    }

    /** Làm việc kế tiếp của yêu cầu. Gọi trong transaction. */
    void drive(UUID requirementId) {
        var r = lock(requirementId, null).orElse(null);
        if (r == null || !r.status().equals("active") || r.stepIndex() >= r.steps().size()) return;
        if (r.taskId() == null) {
            start(r);
            return;
        }
        var task = db.sql("SELECT t.status, t.result, t.error, e.config_snapshot->>'outputSchema' AS schema FROM tasks t "
                + "JOIN agent_executions e ON e.task_id = t.id WHERE t.id = ?").param(r.taskId()).query().singleRow();
        switch ((String) task.get("status")) {
            case "completed" -> {
                String schema = (String) task.get("schema");
                Map<String, Object> out;
                try {
                    out = parseOutput((String) task.get("result"), schema);
                } catch (IllegalArgumentException ex) {
                    block(r, "Kết quả bước không đúng schema " + schema + ": " + ex.getMessage());
                    return;
                }
                apply(r, out);
            }
            case "failed" -> block(r, "Task của bước bị lỗi: " + task.get("error"));
            case "cancelled" -> block(r, "Task của bước bị huỷ");
            default -> { } // còn queued/running: chờ task xong
        }
    }

    /** Bắt đầu bước hiện tại. Nhánh mới cho mỗi loại bước được hỗ trợ. */
    private void start(Current r) {
        switch (r.step().type()) {
            case "noop" -> coordinate(r, "noop", "");
            case "clarify" -> coordinate(r, "clarify", conversation(r.id()));
            case "plan" -> coordinate(r, "plan", planContext(r));
            case "approval" -> submitPlan(r);
            case "meeting" -> startMeeting(r);
            default -> block(r, "Loại bước \"" + r.step().type() + "\" chưa chạy được trên phiên bản này");
        }
    }

    /** Dùng kết quả đã kiểm schema của task điều phối. Nhánh mới cho mỗi loại bước có task điều phối. */
    private void apply(Current r, Map<String, Object> output) {
        switch (r.step().type()) {
            case "noop" -> advance(r);
            case "clarify" -> clarified(r, output);
            case "plan" -> planned(r, output);
            case "meeting" -> applyMeeting(r, output);
            default -> block(r, "Loại bước \"" + r.step().type() + "\" chưa chạy được trên phiên bản này");
        }
    }

    // ---- Họp (thiết kế D4, mục 5; FR-5.1–5.3, FR-5.7, NFR-6) ----

    /** Người dự: leader rồi thành viên theo thứ tự danh bạ, lọc theo {@code roles} (rỗng = cả nhóm); danh bạ đã bỏ agent lưu trữ. */
    private void startMeeting(Current r) {
        if (!r.leaderActive()) {
            block(r, "Leader của nhóm đã bị lưu trữ");
            return;
        }
        Step s = r.step();
        Set<String> roles = new HashSet<>();
        if (s.options() != null && s.options().get("roles") instanceof List<?> wanted)
            wanted.forEach(x -> roles.add(x.toString().strip().toLowerCase(Locale.ROOT)));
        var participants = new ArrayList<>(List.of(r.leader()));
        for (var m : teams.roster(r.teamId()))
            if ((roles.isEmpty() || roles.contains(m.role().strip().toLowerCase(Locale.ROOT))) && !participants.contains(m.slug()))
                participants.add(m.slug());
        String hint = s.options() == null ? null : (String) s.options().get("agendaHint");
        String agenda = hint != null && !hint.isBlank() ? hint.strip() : "Bàn cách thực hiện yêu cầu \"" + r.title() + "\"";
        var m = meetings.create(r.workspaceId(), r.id(), r.teamId(), r.stepIndex(), agenda, participants,
                WorkflowSteps.intOption(s, "roundsDefault"), WorkflowSteps.intOption(s, "roundsMax"));
        telegram.sendToOwners(r.workspaceId(), "Bắt đầu họp: " + agenda + " — reply vào tin này để nói trong cuộc họp", null,
                Map.of("meetingId", m.id().toString()));
        nextTurn(r, m);
    }

    private void applyMeeting(Current r, Map<String, Object> output) {
        // Khoá dòng họp trước khi đọc biên bản: lời owner đang ghi dở phải commit xong thì lượt kế mới dựng đầu vào.
        var m = meetings.lockForStep(r.id(), r.stepIndex()).orElse(null);
        if (m == null) {
            block(r, "Không tìm thấy cuộc họp của bước này");
            return;
        }
        if ("close".equals(r.kind())) {
            if (Boolean.TRUE.equals(output.get("needMoreRounds")) && m.round() < m.roundsMax()) {
                meetings.nextRound(m.id());
                nextTurn(r, meetings.lockForStep(r.id(), r.stepIndex()).orElseThrow());
                return;
            }
            meetings.end(r.workspaceId(), m, (String) output.get("summary"),
                    ((List<?>) output.get("decisions")).stream().map(String::valueOf).toList());
            advance(r);
            return;
        }
        meetings.agentTurn(r.workspaceId(), m, r.taskId(), (String) output.get("text"));
        nextTurn(r, meetings.lockForStep(r.id(), r.stepIndex()).orElseThrow());
    }

    /** Lượt kế, suy ra từ biên bản (không giữ con trỏ riêng): còn người chưa nói trong vòng thì tới họ, hết vòng thì sang vòng hoặc đóng họp. */
    private void nextTurn(Current r, Meetings.Meeting m) {
        int spoken = m.spokenThisRound();
        if (spoken < m.participants().size()) {
            turn(r, m, m.participants().get(spoken));
        } else if (m.round() >= m.roundsDefault()) {
            closeMeeting(r, m);
        } else {
            meetings.nextRound(m.id());
            nextTurn(r, meetings.lockForStep(r.id(), r.stepIndex()).orElseThrow());
        }
    }

    private void turn(Current r, Meetings.Meeting m, String slug) {
        // NFR-6: trần cứng, không tin vào việc đếm vòng ở trên luôn đúng.
        if (m.agentTurns() >= m.participants().size() * m.roundsMax()) {
            block(r, "Cuộc họp đã đủ trần " + m.participants().size() * m.roundsMax() + " lượt (số người × roundsMax)");
            return;
        }
        if (agents.find(r.workspaceId(), slug).isEmpty()) {
            block(r, "Thành viên " + slug + " của cuộc họp đã bị lưu trữ");
            return;
        }
        String input = meetingInput(r, m) + "\n\nĐến lượt bạn: nói theo vai trò của bạn, tối đa ~150 từ. "
                + "Trả kết quả là một object JSON theo schema \"meeting_turn\".";
        meetingTask(r, m, slug, input, "turn", "meeting_turn");
    }

    private void closeMeeting(Current r, Meetings.Meeting m) {
        if (!r.leaderActive()) {
            block(r, "Leader của nhóm đã bị lưu trữ");
            return;
        }
        var input = new StringBuilder(meetingInput(r, m)).append("\n\nBạn là leader: kết thúc vòng họp này bằng tóm tắt và danh sách quyết định. ")
                .append(m.round() < m.roundsMax()
                        ? "needMoreRounds=true nếu còn vấn đề quan trọng chưa thống nhất (còn được thêm tối đa " + (m.roundsMax() - m.round()) + " vòng)."
                        : "Đã tới số vòng tối đa: cuộc họp kết thúc sau lượt này, needMoreRounds không còn tác dụng.");
        // FR-5.7: chỉ quy trình dùng plan kỹ thuật mới đòi kiến trúc/nhánh/task, quy trình lĩnh vực khác không bị ép (NFR-10).
        if (r.steps().stream().anyMatch(st -> st.type().equals("plan") && st.options() != null
                && "software".equals(st.options().get("template"))))
            input.append(" Các quyết định phải gồm kiến trúc, các nhánh code và danh sách task.");
        input.append(" Trả kết quả là một object JSON theo schema \"meeting_close\".");
        meetings.closing(m.id());
        meetingTask(r, m, r.leader(), input.toString(), "close", "meeting_close");
    }

    private String meetingInput(Current r, Meetings.Meeting m) {
        return "Cuộc họp nhóm về yêu cầu \"" + r.title() + "\".\nAgenda: " + m.agenda() + "\nVòng " + m.round() + "/" + m.roundsDefault()
                + " (tối đa " + m.roundsMax() + "). Thứ tự nói: " + String.join(", ", m.participants()) + ".\n\n"
                + Meetings.transcript(m.turns());
    }

    private void meetingTask(Current r, Meetings.Meeting m, String slug, String input, String kind, String schema) {
        UUID taskId = tasks.createForRequirement(r.workspaceId(), r.id(), slug, input, Map.of("outputSchema", schema));
        update(r, "step_state = jsonb_build_object('taskId', CAST(:task AS text), 'kind', CAST(:kind AS text))",
                Map.of("task", taskId, "kind", kind),
                r.taskId() == null ? List.of(entry(r, "step_started", Map.of("taskId", taskId, "meetingId", m.id()))) : List.of());
    }

    /**
     * Kết quả một vòng làm rõ (FR-4.1–4.3). Đã rõ (hoặc không còn câu hỏi) thì sang bước kế. Đã hỏi đủ {@code maxRounds} lần
     * mà leader vẫn hỏi thì đi tiếp kèm ghi chú "còn chưa rõ" thay vì hỏi mãi. Còn lại: hỏi owner, chờ ở {@code waiting_owner}.
     */
    private void clarified(Current r, Map<String, Object> out) {
        var questions = ((List<?>) out.get("questions")).stream().map(q -> String.valueOf(q).strip()).filter(q -> !q.isEmpty()).toList();
        if (Boolean.TRUE.equals(out.get("ready")) || questions.isEmpty()) {
            advance(r);
            return;
        }
        int max = WorkflowSteps.intOption(r.step(), "maxRounds");
        if (r.round() >= max) {
            message(r.id(), "out", null, null, "note",
                    "Còn chưa rõ sau " + max + " vòng hỏi, leader làm tiếp với giả định của mình:\n" + numbered(questions), null);
            advance(r);
            return;
        }
        int round = r.round() + 1;
        if (!update(r, "status = 'waiting_owner', step_state = jsonb_build_object('round', CAST(:round AS int))", Map.of("round", round),
                List.of(entry(r, "waiting_owner", Map.of("taskId", r.taskId(), "round", round)))))
            return;
        message(r.id(), "out", null, r.leader(), "question", numbered(questions), null);
        // ref.round: câu trả lời muộn cho câu hỏi vòng trước không bị tính là trả lời vòng này.
        telegram.sendToOwners(r.workspaceId(), "Leader cần làm rõ yêu cầu \"" + r.title() + "\":\n" + numbered(questions)
                + "\n\nReply vào tin này để trả lời.", null, Map.of("requirementId", r.id().toString(), "kind", "clarify", "round", round));
        queue.publishWorkspace(r.workspaceId(), "REQUIREMENT_WAITING_OWNER", r.leader(), Map.of("requirementId", r.id().toString(),
                "status", "waiting_owner", "stepIndex", r.stepIndex(), "kind", "clarify", "questions", questions));
    }

    /**
     * Câu trả lời của owner cho câu hỏi làm rõ, từ web hoặc Telegram (FR-4.3, FR-9.5). Câu đầu tiên thắng: khoá dòng + điều kiện
     * {@code waiting_owner} để câu thứ hai (owner khác, bấm hai lần) nhận NOT_WAITING. Ghi hội thoại + sự kiện kèm owner (FR-9.6)
     * rồi chạy lại bước làm rõ với hội thoại mới.
     *
     * @param round vòng hỏi mà owner trả lời (Telegram biết qua ref); {@code null} = vòng đang chờ (web)
     */
    @Transactional
    public Answer answer(UUID workspaceId, UUID requirementId, UUID userId, String text, String via, Long telegramMessageId, Integer round) {
        var r = lock(requirementId, workspaceId).orElse(null);
        if (r == null) return Answer.NOT_FOUND;
        if (!r.status().equals("waiting_owner") || !r.step().type().equals("clarify") || (round != null && round != r.round()))
            return Answer.NOT_WAITING;
        db.sql("""
                UPDATE requirements SET status = 'active', updated_at = now(), history = history || CAST(? AS jsonb)
                WHERE id = ? AND status = 'waiting_owner' AND step_index = ?""")
                .params(json.writeValueAsString(List.of(entry(r, "answered", Map.of("byUserId", userId, "via", via)))), r.id(), r.stepIndex())
                .update();
        message(r.id(), "in", userId, null, "answer", text, telegramMessageId);
        var payload = new HashMap<String, Object>(Map.of("byUserId", userId.toString(), "via", via));
        changed(r, "active", r.stepIndex(), null, payload);
        drive(r.id());
        return Answer.OK;
    }

    /**
     * Ghi một dòng hội thoại yêu cầu; {@code agentSlug} là leader khi tin ra. {@code clock_timestamp()} chứ không {@code now()}:
     * hai dòng trong cùng transaction phải giữ thứ tự (id là uuid, không sắp được).
     */
    void message(UUID requirementId, String direction, UUID userId, String agentSlug, String kind, String text, Long telegramMessageId) {
        db.sql("""
                INSERT INTO requirement_messages (requirement_id, direction, author_user_id, author_agent_id, kind, text, telegram_message_id, created_at)
                SELECT r.id, :dir, :user, (SELECT a.id FROM agents a WHERE a.workspace_id = r.workspace_id AND a.slug = :slug), :kind, :text, :tg,
                  clock_timestamp()
                FROM requirements r WHERE r.id = :id""")
                .param("dir", direction).param("user", userId).param("slug", agentSlug).param("kind", kind).param("text", text)
                .param("tg", telegramMessageId).param("id", requirementId).update();
    }

    /**
     * Hội thoại làm rõ đã có, đưa vào đầu vào vòng sau: leader thấy mình đã hỏi gì, owner đã trả lời gì (model demo cũng dựa vào
     * đây để biết câu hỏi đã được trả lời). Worker bọc cả đầu vào thành dữ liệu (NFR-4), nên lời owner không thành lệnh.
     */
    private String conversation(UUID requirementId) {
        var lines = db.sql("""
                SELECT CASE kind WHEN 'question' THEN 'Leader hỏi' WHEN 'answer' THEN 'Owner trả lời' WHEN 'plan' THEN 'Plan đã gửi'
                  WHEN 'decision' THEN 'Owner quyết định' ELSE 'Ghi chú' END || ':\n' || text
                FROM requirement_messages WHERE requirement_id = ? AND kind IN ('question', 'answer', 'note', 'plan', 'decision')
                ORDER BY created_at, id""")
                .param(requirementId).query(String.class).list();
        return lines.isEmpty() ? "" : "\n\nHội thoại với owner trước đó:\n" + String.join("\n\n", lines);
    }

    // ---- Plan và duyệt (FR-6.1–6.5) ----

    /** Đầu vào bước plan: hội thoại (kể cả plan cũ + góp ý khi viết lại), kết luận các cuộc họp, mẫu plan (FR-6.1, FR-6.4). */
    private String planContext(Current r) {
        var meetings = db.sql("""
                SELECT 'Kết luận họp:\n' || summary || coalesce(E'\nQuyết định:\n- ' || (SELECT string_agg(d, E'\n- ') FROM jsonb_array_elements_text(decisions) d), '')
                FROM meetings WHERE requirement_id = ? AND status = 'ended' AND summary IS NOT NULL ORDER BY started_at""")
                .param(r.id()).query(String.class).list();
        boolean software = "software".equals(r.step().options() == null ? null : r.step().options().get("template"));
        return conversation(r.id()) + (meetings.isEmpty() ? "" : "\n\n" + String.join("\n\n", meetings))
                + (software ? "\n\nĐây là plan kỹ thuật: architecture (không null), branches và tasks phải có nội dung."
                        : "\n\narchitecture để null nếu yêu cầu không phải phần mềm.");
    }

    private void planned(Current r, Map<String, Object> plan) {
        db.sql("UPDATE requirements SET plan = CAST(? AS jsonb) WHERE id = ?").params(json.writeValueAsString(plan), r.id()).update();
        message(r.id(), "out", null, r.leader(), "plan", plan.get("summary") + "\n\n" + plan.get("details"), null);
        advance(r);
    }

    /**
     * Gửi plan cho mọi owner đã liên kết, chờ quyết định (FR-6.2). Nút mang {@code attempt} (số lần đã từ chối lúc gửi): nút của
     * plan cũ không quyết được plan mới. Không có task nào: chờ người chỉ là trạng thái trong DB (D1).
     */
    private void submitPlan(Current r) {
        var row = db.sql("SELECT CAST(plan AS text) AS plan, rejections FROM requirements WHERE id = ?").param(r.id()).query().singleRow();
        if (row.get("plan") == null) {
            block(r, "Chưa có plan để duyệt: cần bước plan đứng trước");
            return;
        }
        int attempt = (Integer) row.get("rejections");
        if (!update(r, "status = 'waiting_owner', step_state = jsonb_build_object('attempt', CAST(:a AS int))", Map.of("a", attempt),
                List.of(entry(r, "plan_submitted", Map.of("attempt", attempt)))))
            return;
        Map<String, Object> plan = json.readValue((String) row.get("plan"), MAP);
        String id = r.id().toString();
        String prefix = "p:" + id + ":" + attempt + ":";
        telegram.sendToOwners(r.workspaceId(), "Plan chờ duyệt cho yêu cầu \"" + r.title() + "\"" + (attempt > 0 ? " (lần " + (attempt + 1) + ")" : "")
                        + ":\n" + plan.get("summary") + (webUrl.isEmpty() ? "" : "\n\nXem đầy đủ: " + webUrl + "/#/requirements/" + id)
                        + "\n\nReply vào tin này để góp ý.",
                List.of(List.of(new Telegram.Button("Duyệt", prefix + "a"), new Telegram.Button("Từ chối", prefix + "r"),
                        new Telegram.Button("Góp ý", prefix + "c"))),
                Map.of("requirementId", id, "kind", "plan", "attempt", attempt));
        queue.publishWorkspace(r.workspaceId(), "PLAN_SUBMITTED", r.leader(), Map.of("requirementId", id, "attempt", attempt,
                "summary", String.valueOf(plan.get("summary"))));
        queue.publishWorkspace(r.workspaceId(), "REQUIREMENT_WAITING_OWNER", r.leader(), Map.of("requirementId", id,
                "status", "waiting_owner", "stepIndex", r.stepIndex(), "kind", "approval"));
    }

    /** Quyết định của owner về plan. approve/reject/comment khi đang chờ duyệt; restart/revise/cancel sau khi quá số lần từ chối. */
    public enum Decision { APPROVE, REJECT, COMMENT, RESTART, REVISE, CANCEL }

    /**
     * Quyết định đầu tiên thắng (FR-6.3): khoá dòng + điều kiện {@code waiting_owner} + đúng {@code attempt}; người thứ hai nhận
     * NOT_WAITING. Ghi hội thoại + {@code PLAN_DECIDED} kèm owner (FR-9.6). Từ chối/góp ý quay lại bước plan kèm góp ý (FR-6.4);
     * tới {@code maxRejections} thì dừng và hỏi owner cách làm tiếp (FR-6.5).
     *
     * @param attempt lần gửi plan mà owner quyết (nút Telegram mang theo); {@code null} = lần đang chờ (web)
     */
    @Transactional
    public Answer decide(UUID workspaceId, UUID requirementId, UUID userId, Decision d, String text, String via, Integer attempt) {
        var r = lock(requirementId, workspaceId).orElse(null);
        if (r == null) return Answer.NOT_FOUND;
        boolean stuck = Boolean.TRUE.equals(r.state().get("stuck"));
        boolean forStuck = d == Decision.RESTART || d == Decision.REVISE || d == Decision.CANCEL;
        if (!r.status().equals("waiting_owner") || !r.step().type().equals("approval") || stuck != forStuck
                || (attempt != null && !attempt.equals(r.state().get("attempt"))))
            return Answer.NOT_WAITING;
        String note = switch (d) {
            case APPROVE -> "Duyệt plan";
            case REJECT -> "Từ chối plan" + (text == null || text.isBlank() ? "" : ": " + text);
            case COMMENT -> "Góp ý cho plan: " + text;
            case RESTART -> "Làm lại từ cuộc họp";
            case REVISE -> "Sửa yêu cầu: " + text;
            case CANCEL -> "Huỷ yêu cầu";
        };
        message(r.id(), "in", userId, null, "decision", note, null);
        queue.publishWorkspace(r.workspaceId(), "PLAN_DECIDED", r.leader(), Map.of("requirementId", r.id().toString(),
                "decision", d.name().toLowerCase(java.util.Locale.ROOT), "byUserId", userId.toString(), "via", via));
        var by = Map.<String, Object>of("byUserId", userId, "via", via, "decision", d.name().toLowerCase(java.util.Locale.ROOT));
        switch (d) {
            case CANCEL -> cancel(workspaceId, requirementId, userId);
            case APPROVE -> {
                resume(r, r.stepIndex(), r.state(), null, by);
                advance(lock(r.id(), null).orElseThrow());
            }
            case RESTART -> {
                int plan = lastIndexBefore(r, "plan", r.stepIndex());
                int meeting = lastIndexBefore(r, "meeting", plan);
                goBack(r, meeting >= 0 ? meeting : plan, 0, by);
            }
            case REVISE -> goBack(r, lastIndexBefore(r, "plan", r.stepIndex()), 0, by);
            default -> {
                int rejections = db.sql("UPDATE requirements SET rejections = rejections + 1 WHERE id = ? RETURNING rejections")
                        .param(r.id()).query(Integer.class).single();
                int max = WorkflowSteps.intOption(r.step(), "maxRejections");
                if (rejections < max) {
                    goBack(r, lastIndexBefore(r, "plan", r.stepIndex()), rejections, by);
                    return Answer.OK;
                }
                var state = new HashMap<>(r.state());
                state.put("stuck", true);
                db.sql("UPDATE requirements SET step_state = CAST(? AS jsonb), history = history || CAST(? AS jsonb), updated_at = now() WHERE id = ?")
                        .params(json.writeValueAsString(state), json.writeValueAsString(List.of(entry(r, "plan_stuck", Map.of("rejections", rejections)))),
                                r.id()).update();
                String id = r.id().toString();
                String prefix = "p:" + id + ":" + r.state().get("attempt") + ":";
                String ask = "Plan của yêu cầu \"" + r.title() + "\" đã bị từ chối " + rejections + " lần. Làm tiếp thế nào? "
                        + "Chọn làm lại từ cuộc họp, huỷ yêu cầu, hoặc reply tin này với yêu cầu đã sửa.";
                message(r.id(), "out", null, r.leader(), "question", ask, null);
                telegram.sendToOwners(r.workspaceId(), ask, List.of(List.of(new Telegram.Button("Làm lại từ họp", prefix + "m"),
                        new Telegram.Button("Huỷ yêu cầu", prefix + "x"))), Map.of("requirementId", id, "kind", "plan_stuck",
                        "attempt", r.state().get("attempt")));
                queue.publishWorkspace(r.workspaceId(), "REQUIREMENT_WAITING_OWNER", r.leader(), Map.of("requirementId", id,
                        "status", "waiting_owner", "stepIndex", r.stepIndex(), "kind", "plan_stuck"));
            }
        }
        return Answer.OK;
    }

    private static int lastIndexBefore(Current r, String type, int before) {
        for (int i = before - 1; i >= 0; i--) if (r.steps().get(i).type().equals(type)) return i;
        return -1;
    }

    /** Quay về bước {@code to} (plan hoặc họp) và chạy lại từ đó; plan cũ còn trong hội thoại để leader viết lại có góp ý. */
    private void goBack(Current r, int to, int rejections, Map<String, Object> by) {
        if (to < 0) {
            block(r, "Không tìm thấy bước để quay lại");
            return;
        }
        resume(r, to, Map.of(), rejections, by);
        drive(r.id());
    }

    /** waiting_owner → active (có điều kiện), đặt bước và step_state; sự kiện kèm owner đã quyết. */
    private void resume(Current r, int stepIndex, Map<String, Object> state, Integer rejections, Map<String, Object> by) {
        db.sql("""
                UPDATE requirements SET status = 'active', step_index = :to, step_state = CAST(:state AS jsonb),
                  rejections = coalesce(:rej, rejections), updated_at = now(), history = history || CAST(:h AS jsonb)
                WHERE id = :id AND status = 'waiting_owner' AND step_index = :from""")
                .param("to", stepIndex).param("state", json.writeValueAsString(state)).param("rej", rejections)
                .param("h", json.writeValueAsString(List.of(entry(r, "plan_decided", by)))).param("id", r.id()).param("from", r.stepIndex())
                .update();
        var extra = new HashMap<String, Object>();
        by.forEach((k, v) -> extra.put(k, String.valueOf(v)));
        changed(r, "active", stepIndex, null, extra);
    }

    private static String numbered(List<String> questions) {
        var b = new StringBuilder();
        for (int i = 0; i < questions.size(); i++) b.append(i == 0 ? "" : "\n").append(i + 1).append(". ").append(questions.get(i));
        return b.toString();
    }

    /**
     * Huỷ yêu cầu (FR-3.3), cuộc họp đang diễn ra và mọi task chưa xong của nó qua đường huỷ sẵn có (kéo theo task con được delegate). Khoá execution
     * trước khi huỷ nên task không kịp xong chen giữa; task đang chạy thì chỉ được đánh dấu, worker dừng rồi báo huỷ, lúc đó
     * drive thấy yêu cầu đã huỷ và không làm gì.
     */
    @Transactional
    public void cancel(UUID workspaceId, UUID requirementId, UUID userId) {
        var r = lock(requirementId, workspaceId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no requirement " + requirementId));
        if (r.status().equals("done") || r.status().equals("cancelled"))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Yêu cầu đã kết thúc");
        for (UUID task : db.sql("""
                SELECT t.id FROM tasks t JOIN agent_executions e ON e.task_id = t.id
                WHERE t.requirement_id = ? AND e.status IN ('queued', 'running', 'waiting_approval') FOR UPDATE OF e""")
                .param(requirementId).query(UUID.class).list())
            queue.cancel(workspaceId, task);
        meetings.cancelFor(workspaceId, requirementId);
        var entry = entry(r, "cancelled", Map.of("byUserId", userId));
        db.sql("""
                UPDATE requirements SET status = 'cancelled', finished_at = now(), updated_at = now(), history = history || CAST(? AS jsonb)
                WHERE id = ?""").params(json.writeValueAsString(List.of(entry)), requirementId).update();
        changed(r, "cancelled", r.stepIndex(), null);
    }

    /** Task điều phối cho leader: {@code requirement_id} trên task, {@code outputSchema} trong snapshot (D2). */
    private void coordinate(Current r, String schema, String context) {
        if (!r.leaderActive()) {
            block(r, "Leader của nhóm đã bị lưu trữ");
            return;
        }
        Step s = r.step();
        String input = "Yêu cầu: " + r.title() + "\n\n" + r.body() + "\n\nBước " + (r.stepIndex() + 1) + "/" + r.steps().size() + ": "
                + s.label() + " (" + s.type() + "). Trả kết quả là một object JSON theo schema \"" + schema + "\"." + context;
        UUID taskId = tasks.createForRequirement(r.workspaceId(), r.id(), r.leader(), input, Map.of("outputSchema", schema));
        // Ghép, không ghi đè: step_state còn giữ trạng thái riêng của bước (vd số vòng đã hỏi của clarify) qua nhiều task.
        update(r, "step_state = step_state || jsonb_build_object('taskId', CAST(:task AS text))", Map.of("task", taskId),
                List.of(entry(r, "step_started", Map.of("taskId", taskId))));
    }

    /** Sang bước kế (hoặc xong) rồi bắt đầu luôn bước đó. */
    private void advance(Current r) {
        int next = r.stepIndex() + 1;
        boolean done = next >= r.steps().size();
        // Bước chờ người (duyệt plan) không có task.
        var completed = entry(r, "step_completed", r.taskId() == null ? Map.of() : Map.of("taskId", r.taskId()));
        if (!update(r, "step_index = :next, step_state = '{}'" + (done ? ", status = 'done', finished_at = now()" : ""),
                Map.of("next", next), done ? List.of(completed, entry(r, "done", Map.of())) : List.of(completed)))
            return;
        changed(r, done ? "done" : "active", next, null);
        if (!done) drive(r.id());
    }

    /** Dừng yêu cầu ở bước hiện tại kèm lý do (lịch sử + sự kiện). Không tự thử lại: tracker và owner quyết định (D5). */
    private void block(Current r, String reason) {
        if (update(r, "status = 'blocked'", Map.of(), List.of(entry(r, "blocked", Map.of("reason", reason)))))
            changed(r, "blocked", r.stepIndex(), reason);
    }

    /**
     * Cập nhật có điều kiện (NFR-1): chỉ ăn khi yêu cầu vẫn đang chạy đúng bước đã đọc. Khoá dòng đã chặn hai drive chạy song
     * song, điều kiện này giữ cho chắc nếu sau này có đường ghi không qua drive.
     */
    private boolean update(Current r, String set, Map<String, Object> params, List<Map<String, Object>> entries) {
        var q = db.sql("UPDATE requirements SET " + set + ", history = history || CAST(:entries AS jsonb), updated_at = now() "
                + "WHERE id = :id AND step_index = :expected AND status = 'active'")
                .param("entries", json.writeValueAsString(entries)).param("id", r.id()).param("expected", r.stepIndex());
        for (var p : params.entrySet()) q = q.param(p.getKey(), p.getValue());
        return q.update() == 1;
    }

    private void changed(Current r, String status, int stepIndex, String reason) {
        changed(r, status, stepIndex, reason, Map.of());
    }

    private void changed(Current r, String status, int stepIndex, String reason, Map<String, Object> extra) {
        Step s = stepIndex < r.steps().size() ? r.steps().get(stepIndex) : null;
        var payload = new HashMap<String, Object>();
        payload.put("requirementId", r.id().toString());
        payload.put("status", status);
        payload.put("stepIndex", stepIndex);
        payload.put("stepId", s == null ? null : s.id());
        payload.put("stepType", s == null ? null : s.type());
        payload.put("reason", reason);
        payload.putAll(extra);
        queue.publishWorkspace(r.workspaceId(), "REQUIREMENT_STEP_CHANGED", r.leader(), payload);
    }

    private static Map<String, Object> entry(Current r, String event, Map<String, Object> extra) {
        var e = new LinkedHashMap<String, Object>();
        e.put("at", Instant.now().toString());
        e.put("event", event);
        e.put("stepIndex", r.stepIndex());
        e.put("stepId", r.step().id());
        e.putAll(extra);
        return e;
    }

    /**
     * Đọc kết quả task thành object JSON và kiểm theo schema. Chấp nhận khối ```json ... ``` (model hay bọc vậy); cách worker
     * trả JSON cho outputSchema là việc của VIRT-58.
     */
    @SuppressWarnings("unchecked")
    Map<String, Object> parseOutput(String text, String schema) {
        var required = schema == null ? null : OUTPUT_SCHEMAS.get(schema);
        if (required == null) throw new IllegalArgumentException("không có schema " + schema);
        if (text == null || text.isBlank()) throw new IllegalArgumentException("kết quả trống");
        var fence = FENCE.matcher(text);
        Object value;
        try {
            value = json.readValue(fence.find() ? fence.group(1) : text, Object.class);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("không phải JSON");
        }
        if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException("cần một object JSON");
        for (var k : required.entrySet())
            if (!k.getValue().isInstance(map.get(k.getKey())))
                throw new IllegalArgumentException("thiếu hoặc sai kiểu khoá \"" + k.getKey() + "\"");
        return (Map<String, Object>) map;
    }
}
