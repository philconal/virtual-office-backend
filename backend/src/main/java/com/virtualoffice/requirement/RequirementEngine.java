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
import java.time.OffsetDateTime;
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
            "split", Map.of("parts", List.class),
            "alert_decision", Map.of("action", String.class, "reason", String.class),
            "review", Map.of("passed", Boolean.class, "issues", List.class),
            "meeting_turn", Map.of("text", String.class),
            "meeting_close", Map.of("summary", String.class, "decisions", List.class, "needMoreRounds", Boolean.class),
            "report", Map.of("summary", String.class, "parts", List.class, "unfinished", List.class));

    /** Kết quả {@link #answer}: không ném lỗi, vì handler Telegram gọi trong transaction của update (lỗi = mất cả tin trả lời). */
    public enum Answer { OK, NOT_WAITING, NOT_FOUND, INVALID }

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
                WHERE (r.status = 'active' AND NOT EXISTS (SELECT 1 FROM tasks t WHERE t.requirement_id = r.id AND t.finished_at IS NULL))
                  -- Người thật hết bận không phát sự kiện cho yêu cầu: job này là thứ xem lại mỗi phút (FR-11.9).
                  OR r.status = 'waiting_person'
                  OR (r.status = 'active' AND EXISTS (SELECT 1 FROM requirement_parts p WHERE p.requirement_id = r.id AND p.status = 'waiting_person'))""")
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
        if (r == null || r.stepIndex() >= r.steps().size()) return;
        if (!r.status().equals("active") && !r.status().equals("waiting_person")) return;
        if (r.taskId() == null) {
            // Chỉ gác trước khi bước bắt đầu (step_state chưa có gì ngoài khoá person): người bận giữa chừng không dừng bước dở.
            if (needsPerson(r.step()) && r.state().keySet().stream().allMatch("person"::equals)) {
                r = personGate(r);
                if (r == null) return;
            }
            if (!r.status().equals("active")) return;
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
            case "assign" -> assign(r);
            case "review" -> review(r);
            case "meeting" -> startMeeting(r);
            case "report" -> coordinate(r, "report", "\n\n" + planText(r) + "\n\nKết quả các phần việc:\n" + partResults(r)
                    + "\n\nViết báo cáo cuối cho owner: tóm tắt, từng phần việc (người làm, trạng thái, kết quả ngắn), việc chưa xong và lý do.");
            default -> block(r, "Loại bước \"" + r.step().type() + "\" chưa chạy được trên phiên bản này");
        }
    }

    /** Dùng kết quả đã kiểm schema của task điều phối. Nhánh mới cho mỗi loại bước có task điều phối. */
    private void apply(Current r, Map<String, Object> output) {
        switch (r.step().type()) {
            case "noop" -> advance(r);
            case "clarify" -> clarified(r, output);
            case "plan" -> planned(r, output);
            case "assign" -> split(r, output, "working");
            case "review" -> split(r, output, "reworking");
            case "meeting" -> applyMeeting(r, output);
            case "report" -> reported(r, output);
            default -> block(r, "Loại bước \"" + r.step().type() + "\" chưa chạy được trên phiên bản này");
        }
    }

    // ---- Báo cáo cuối (FR-10.1–10.2) ----

    /** Lưu báo cáo vào yêu cầu, ghi hội thoại, gửi mọi owner đã liên kết; report là bước cuối nên advance đóng yêu cầu ở {@code done}. */
    private void reported(Current r, Map<String, Object> report) {
        var text = new StringBuilder("Báo cáo cuối yêu cầu \"" + r.title() + "\":\n" + report.get("summary"));
        var parts = (List<?>) report.get("parts");
        if (!parts.isEmpty()) text.append("\n\nPhần việc:");
        for (Object o : parts) {
            if (!(o instanceof Map<?, ?> p)) {
                block(r, "Kết quả bước không đúng schema report: mỗi phần việc phải là một object");
                return;
            }
            text.append("\n- ").append(p.get("title")).append(" (").append(p.get("agent")).append(", ").append(p.get("status"))
                    .append("): ").append(p.get("result"));
        }
        var unfinished = ((List<?>) report.get("unfinished")).stream().map(String::valueOf).toList();
        if (!unfinished.isEmpty()) text.append("\n\nChưa xong:\n").append(numbered(unfinished));
        db.sql("UPDATE requirements SET report = CAST(? AS jsonb) WHERE id = ?").params(json.writeValueAsString(report), r.id()).update();
        message(r.id(), "out", null, r.leader(), "report", text.toString(), null);
        String id = r.id().toString();
        telegram.sendToOwners(r.workspaceId(), text.toString(), null, Map.of("requirementId", id, "kind", "report"));
        queue.publishWorkspace(r.workspaceId(), "REPORT_SENT", r.leader(), Map.of("requirementId", id,
                "summary", String.valueOf(report.get("summary"))));
        advance(r);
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
        return conversation(r.id()) + (meetings.isEmpty() ? "" : "\n\n" + String.join("\n\n", meetings)) + rosterSection(r)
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

    // ---- Chia việc, làm việc, review (FR-7.1–7.4) ----

    /** Số vòng review không đạt tối đa trước khi dừng chờ người quyết (tránh leader và reviewer vòng mãi, NFR-6). */
    static final int MAX_REVIEW_ROUNDS = 3;

    /**
     * Bước {@code assign}: chưa có phần việc thì leader chia (task {@code split}); đã chia ({@code phase=working}) thì mỗi lần
     * một phần xong chỉ cần đồng bộ trạng thái phần và xem đã xong hết chưa. Không giữ gì trong bộ nhớ (NFR-1).
     */
    private void assign(Current r) {
        if (!"working".equals(r.state().get("phase"))) {
            coordinate(r, "split", splitContext(r, null));
            return;
        }
        var parts = syncParts(r);
        // Phần lỗi/bị huỷ: đứng chờ, không tự giao lại (D5); tracker báo leader và thực hiện quyết định (giao lại, bỏ, chia lại).
        if (parts.running() > 0 || !parts.broken().isEmpty()) return;
        advance(r);
    }

    /**
     * Bước {@code review}: mỗi người có vai trò trong {@code roles} (rỗng = leader) review song song (FR-7.3). Có lỗi thì leader
     * quyết qua task {@code split} kèm danh sách lỗi: trả phần việc là làm lại phần đó rồi review lại, rỗng là chấp nhận.
     */
    private void review(Current r) {
        Object phase = r.state().get("phase");
        if ("reworking".equals(phase)) {
            var parts = syncParts(r);
            if (parts.running() > 0 || !parts.broken().isEmpty()) return; // như assign: tracker lo phần hỏng
            phase = null;
        }
        int round = r.state().get("reviewRound") instanceof Number n ? n.intValue() : 0;
        if (!"reviewing".equals(phase)) {
            startReview(r, round + 1);
            return;
        }
        var tasks = db.sql("SELECT status, result, error FROM tasks WHERE id IN (:ids)")
                .param("ids", ((List<?>) r.state().get("tasks")).stream().map(x -> UUID.fromString(x.toString())).toList()).query().listOfRows();
        if (tasks.stream().anyMatch(t -> !List.of("completed", "failed", "cancelled").contains((String) t.get("status")))) return;
        var issues = new ArrayList<String>();
        boolean passed = true;
        for (var t : tasks) {
            if (!"completed".equals(t.get("status"))) {
                block(r, "Task review bị lỗi hoặc bị huỷ: " + t.get("error"));
                return;
            }
            Map<String, Object> out;
            try {
                out = parseOutput((String) t.get("result"), "review");
            } catch (IllegalArgumentException ex) {
                block(r, "Kết quả review không đúng schema review: " + ex.getMessage());
                return;
            }
            passed &= Boolean.TRUE.equals(out.get("passed"));
            ((List<?>) out.get("issues")).forEach(i -> issues.add(String.valueOf(i)));
        }
        if (passed) {
            advance(r);
            return;
        }
        message(r.id(), "out", null, r.leader(), "note", "Review vòng " + round + " chưa đạt:\n" + numbered(issues), null);
        if (round >= MAX_REVIEW_ROUNDS) {
            block(r, "Review chưa đạt sau " + round + " vòng");
            return;
        }
        coordinate(r, "split", splitContext(r, issues));
    }

    private void startReview(Current r, int round) {
        Set<String> roles = new HashSet<>();
        if (r.step().options() != null && r.step().options().get("roles") instanceof List<?> wanted)
            wanted.forEach(x -> roles.add(x.toString().strip().toLowerCase(Locale.ROOT)));
        var reviewers = roles.isEmpty() ? List.of(r.leader()) : teams.roster(r.teamId()).stream()
                .filter(m -> roles.contains(m.role().strip().toLowerCase(Locale.ROOT))).map(Teams.RosterEntry::slug).toList();
        if (reviewers.isEmpty()) {
            block(r, "Không còn thành viên nào có vai trò " + roles + " để review");
            return;
        }
        String input = "Yêu cầu: " + r.title() + "\n\n" + r.body() + "\n\n" + planText(r) + "\n\nKết quả các phần việc:\n" + partResults(r)
                + "\n\nReview kết quả so với plan. Trả kết quả là một object JSON theo schema \"review\".";
        var ids = new ArrayList<String>();
        for (String slug : reviewers)
            ids.add(tasks.createForRequirement(r.workspaceId(), r.id(), slug, input, Map.of("outputSchema", "review")).toString());
        update(r, "step_state = CAST(:s AS jsonb)", Map.of("s", json.writeValueAsString(Map.of("phase", "reviewing", "reviewRound", round,
                "tasks", ids))), List.of(entry(r, "review_started", Map.of("round", round, "reviewers", reviewers))));
    }

    /**
     * Kết quả task {@code split} của leader: tạo phần việc + task song song (FR-7.1, FR-7.2). Ở bước review, danh sách rỗng
     * nghĩa là leader chấp nhận kết quả dù review có lỗi.
     */
    @SuppressWarnings("unchecked")
    private void split(Current r, Map<String, Object> out, String phase) {
        var parts = (List<Object>) out.get("parts");
        if (parts.isEmpty()) {
            if (phase.equals("reworking")) {
                message(r.id(), "out", null, r.leader(), "note", "Leader chấp nhận kết quả hiện tại sau review", null);
                advance(r);
            } else {
                block(r, "Leader không chia phần việc nào");
            }
            return;
        }
        var roster = teams.roster(r.teamId());
        int defaultHours = r.step().type().equals("assign") ? WorkflowSteps.intOption(r.step(), "deadlineHours") : 24;
        // Kiểm hết trước khi tạo: một phần sai thì không giao nửa chừng.
        var resolved = new ArrayList<Object[]>();
        var load = new HashMap<String, Integer>();
        for (Object o : parts) {
            if (!(o instanceof Map<?, ?> p) || !(p.get("title") instanceof String title) || title.isBlank()) {
                block(r, "Phần việc thiếu tiêu đề");
                return;
            }
            String agent = p.get("agent") instanceof String a && !a.isBlank() ? a.strip() : null;
            String role = p.get("role") instanceof String x && !x.isBlank() ? x.strip() : null;
            String slug = null;
            if (agent != null && (agent.equals(r.leader()) || roster.stream().anyMatch(m -> m.slug().equals(agent)))) slug = agent;
            else if (role != null)
                // Cùng vai trò nhiều người: người đang nhận ít phần nhất của yêu cầu này, để phần việc chạy song song.
                slug = roster.stream().filter(m -> m.role().strip().equalsIgnoreCase(role))
                        .min(java.util.Comparator.comparingInt(m -> load.getOrDefault(m.slug(), 0))).map(Teams.RosterEntry::slug).orElse(null);
            if (slug == null) {
                block(r, "Phần \"" + title + "\": không có người nhận " + (agent != null ? agent : role != null ? "vai trò " + role : "(thiếu agent/role)")
                        + " trong nhóm");
                return;
            }
            load.merge(slug, 1, Integer::sum);
            int hours = p.get("dueInHours") instanceof Number n ? Math.max(WorkflowSteps.HOURS_MIN, Math.min(WorkflowSteps.HOURS_MAX, n.intValue())) : defaultHours;
            resolved.add(new Object[] {title.strip(), p.get("details") instanceof String d ? d : "", slug, hours,
                    Boolean.TRUE.equals(p.get("needsPerson"))});
        }
        String plan = planText(r);
        for (var p : resolved) {
            // Phần cần người thật chưa sẵn sàng: tạo phần chờ, chưa có task; syncParts giao khi người đó rảnh (FR-11.9).
            boolean waits = (Boolean) p[4] && !partPersonReady(r, (String) p[2]);
            UUID task = waits ? null : tasks.createForRequirement(r.workspaceId(), r.id(), (String) p[2],
                    partInput(r, plan, (String) p[0], (String) p[1], (Integer) p[3]), Map.of());
            var part = db.sql("""
                    INSERT INTO requirement_parts (requirement_id, title, details, agent_id, task_id, due_at, status, needs_person)
                    SELECT ?, ?, ?, a.id, ?, now() + make_interval(hours => ?), ?, ? FROM agents a WHERE a.workspace_id = ? AND a.slug = ?
                    RETURNING id, due_at""").params(r.id(), p[0], p[1], task, p[3], waits ? "waiting_person" : "running", p[4],
                    r.workspaceId(), p[2]).query().singleRow();
            queue.publishWorkspace(r.workspaceId(), "PART_ASSIGNED", (String) p[2], Map.of("requirementId", r.id().toString(),
                    "partId", part.get("id").toString(), "title", p[0], "agent", p[2], "dueAt", part.get("due_at").toString(),
                    "waitingPerson", waits));
        }
        var state = new HashMap<String, Object>(r.state());
        state.remove("taskId");
        state.put("phase", phase);
        update(r, "step_state = CAST(:s AS jsonb)", Map.of("s", json.writeValueAsString(state)),
                List.of(entry(r, "parts_assigned", Map.of("count", resolved.size()))));
    }

    private static String partInput(Current r, String plan, String title, String details, int hours) {
        return "Yêu cầu: " + r.title() + "\n\n" + r.body() + "\n\n" + plan + "\n\nPhần việc của bạn: " + title + "\n" + details
                + "\nHạn: " + hours + " giờ. Làm phần này và trả lời bằng lời: đã làm gì, kết quả ra sao.";
    }

    // ---- Cho tracker (FR-8.4): thực hiện quyết định của leader trên một phần việc ----

    /** Giao lại phần cho agent khác của nhóm (cùng nội dung, hạn tính lại từ bây giờ). false nếu agent không thuộc nhóm. */
    @Transactional
    public boolean reassignPart(UUID requirementId, UUID partId, String slug) {
        var r = lock(requirementId, null).orElse(null);
        if (r == null || !r.status().equals("active")) return false;
        if (!slug.equals(r.leader()) && teams.roster(r.teamId()).stream().noneMatch(m -> m.slug().equals(slug))) return false;
        var part = db.sql("""
                SELECT p.title, coalesce(p.details, '') AS details, greatest(1, ceil(extract(epoch FROM (p.due_at - p.created_at)) / 3600))::int AS hours,
                  t.finished_at IS NOT NULL AS old_done, p.task_id
                FROM requirement_parts p LEFT JOIN tasks t ON t.id = p.task_id WHERE p.id = ? AND p.requirement_id = ? FOR UPDATE OF p""")
                .params(partId, requirementId).query().listOfRows();
        if (part.isEmpty()) return false;
        var p = part.get(0);
        // Task cũ còn chạy (quá hạn, mất heartbeat) thì huỷ trước: một phần chỉ một người làm.
        if (!(Boolean) p.get("old_done") && p.get("task_id") != null) queue.cancel(r.workspaceId(), (UUID) p.get("task_id"));
        UUID task = tasks.createForRequirement(r.workspaceId(), r.id(), slug,
                partInput(r, planText(r), (String) p.get("title"), (String) p.get("details"), (Integer) p.get("hours")), Map.of());
        db.sql("""
                UPDATE requirement_parts SET agent_id = (SELECT id FROM agents WHERE workspace_id = ? AND slug = ?), task_id = ?, status = 'running',
                  result = NULL, finished_at = NULL, due_at = now() + make_interval(hours => ?) WHERE id = ?""")
                .params(r.workspaceId(), slug, task, p.get("hours"), partId).update();
        queue.publishWorkspace(r.workspaceId(), "PART_ASSIGNED", slug, Map.of("requirementId", r.id().toString(), "partId", partId.toString(),
                "title", p.get("title"), "agent", slug, "reassigned", true));
        return true;
    }

    /** Bỏ phần (leader quyết, FR-7.4); {@code resplit} thì leader chia lại phần đó thành phần mới. */
    @Transactional
    public boolean dropPart(UUID requirementId, UUID partId, boolean resplit, String reason) {
        var r = lock(requirementId, null).orElse(null);
        if (r == null || !r.status().equals("active")) return false;
        var title = db.sql("""
                UPDATE requirement_parts SET status = 'dropped', finished_at = coalesce(finished_at, now()) WHERE id = ? AND requirement_id = ?
                RETURNING title, task_id""").params(partId, requirementId).query().listOfRows();
        if (title.isEmpty()) return false;
        if (title.get(0).get("task_id") instanceof UUID t && db.sql("SELECT finished_at IS NULL FROM tasks WHERE id = ?").param(t)
                .query(Boolean.class).single()) queue.cancel(r.workspaceId(), t);
        message(r.id(), "out", null, r.leader(), "note", "Leader bỏ phần \"" + title.get(0).get("title") + "\"" + (resplit ? " và chia lại" : "")
                + (reason == null || reason.isBlank() ? "" : ": " + reason), null);
        if (resplit && r.taskId() == null && List.of("assign", "review").contains(r.step().type()))
            coordinate(r, "split", splitContext(r, List.of("Chia lại phần \"" + title.get(0).get("title") + "\": " + reason)));
        else drive(r.id());
        return true;
    }

    // ---- Người thật trong quy trình (FR-11.9) ----

    /** Trạng thái hiện tại của người thật mà agent đại diện; rỗng khi agent không đại diện ai (hoặc người đó chưa/không còn đồng ý). */
    record Person(String agent, String name, String availability, OffsetDateTime busyUntil) { }

    java.util.Optional<Person> personOf(UUID ws, String slug) {
        return db.sql("""
                SELECT a.slug, l.display_name, coalesce(s.availability, 'unknown') AS availability, s.busy_until
                FROM agents a JOIN person_links l ON l.agent_id = a.id AND l.consent = 'accepted'
                LEFT JOIN person_status s ON s.agent_id = a.id WHERE a.workspace_id = ? AND a.slug = ?""")
                .params(ws, slug).query((rs, n) -> new Person(rs.getString("slug"), rs.getString("display_name"), rs.getString("availability"),
                        rs.getObject("busy_until", OffsetDateTime.class))).optional();
    }

    private static final Set<String> BUSY = Set.of("busy", "in_meeting", "dnd");

    static boolean needsPerson(Step s) {
        return s.options() != null && Boolean.TRUE.equals(s.options().get("needsPerson"));
    }

    private static boolean agentFallback(Step s) {
        return s.options() != null && Boolean.TRUE.equals(s.options().get("agentFallback"));
    }

    /** Phần việc cần người: giao ngay nếu người rảnh, agent không đại diện ai, hoặc người bận mà bước cho phép agent làm thay. */
    private boolean partPersonReady(Current r, String slug) {
        var p = personOf(r.workspaceId(), slug);
        return p.isEmpty() || p.get().availability().equals("available") || (BUSY.contains(p.get().availability()) && agentFallback(r.step()));
    }

    /**
     * Cổng trước bước {@code needsPerson} (người của leader, hoặc người thay owner đã chọn). Rảnh → bước chạy. Bận/đang họp/không
     * làm phiền → chờ tới khi rảnh, không nhắn người đó; bước cho phép thì agent làm thay. Vắng/ngoại tuyến/nghỉ phép/không rõ
     * → hỏi owner: chờ, người thay, làm không có họ. Trả yêu cầu (đã khoá lại) nếu bước được chạy, {@code null} nếu phải chờ.
     */
    @SuppressWarnings("unchecked")
    private Current personGate(Current r) {
        var gate = r.state().get("person") instanceof Map<?, ?> m ? new HashMap<>((Map<String, Object>) m) : new HashMap<String, Object>();
        if (Boolean.TRUE.equals(gate.get("cleared"))) return r;
        String agent = gate.get("agent") instanceof String a ? a : r.leader();
        var person = personOf(r.workspaceId(), agent);
        String availability = person.map(Person::availability).orElse(null);
        String how = availability == null ? "no_person" : availability.equals("available") ? "available"
                : BUSY.contains(availability) && agentFallback(r.step()) ? "agent_fallback" : null;
        if (how != null) {
            gate.put("agent", agent);
            gate.put("cleared", true);
            gate.put("how", how);
            setPersonState(r, "active", gate, "person_ready", Map.of("agent", agent, "how", how));
            if (how.equals("agent_fallback"))
                message(r.id(), "out", null, r.leader(), "note", person.get().name() + " đang bận, agent " + agent + " làm thay bước này.", null);
            if (r.status().equals("waiting_person")) changed(r, "active", r.stepIndex(), null);
            return lock(r.id(), null).orElse(null);
        }
        gate.put("agent", agent);
        gate.put("availability", availability);
        gate.put("until", person.get().busyUntil() == null ? null : person.get().busyUntil().toString());
        if (BUSY.contains(availability) || Boolean.TRUE.equals(gate.get("waitChosen"))) {
            // Đã chờ thì không ghi lại mỗi phút: lịch sử chỉ có lần bắt đầu chờ.
            if (r.status().equals("active")) {
                setPersonState(r, "waiting_person", gate, "waiting_person", Map.of("agent", agent, "availability", availability));
                changed(r, "waiting_person", r.stepIndex(), person.get().name() + " " + availability);
            }
            return null;
        }
        gate.put("asked", true);
        setPersonState(r, "waiting_owner", gate, "person_unavailable", Map.of("agent", agent, "availability", availability));
        String id = r.id().toString();
        String ask = "Bước \"" + r.step().label() + "\" của yêu cầu \"" + r.title() + "\" cần " + person.get().name() + " (agent " + agent
                + ") nhưng người đó đang " + MorningReport.AVAILABILITY.getOrDefault(availability, availability) + ". Chờ, làm không có họ, hoặc reply tin này với agent của người thay.";
        message(r.id(), "out", null, r.leader(), "question", ask, null);
        telegram.sendToOwners(r.workspaceId(), ask, List.of(List.of(new Telegram.Button("Chờ", "n:" + id + ":w"),
                new Telegram.Button("Làm không có họ", "n:" + id + ":x"))), Map.of("requirementId", id, "kind", "person"));
        queue.publishWorkspace(r.workspaceId(), "REQUIREMENT_WAITING_OWNER", r.leader(), Map.of("requirementId", id,
                "status", "waiting_owner", "stepIndex", r.stepIndex(), "kind", "person", "agent", agent));
        changed(r, "waiting_owner", r.stepIndex(), person.get().name() + " " + availability);
        return null;
    }

    /** Ghi trạng thái cổng người thật; điều kiện giống {@link #update} nhưng nhận cả trạng thái chờ người (FR-11.9). */
    private boolean setPersonState(Current r, String status, Map<String, Object> gate, String event, Map<String, Object> extra) {
        return db.sql("""
                UPDATE requirements SET status = :st, step_state = jsonb_build_object('person', CAST(:g AS jsonb)),
                  history = history || CAST(:e AS jsonb), updated_at = now()
                WHERE id = :id AND step_index = :i AND status IN ('active', 'waiting_person', 'waiting_owner')""")
                .param("st", status).param("g", json.writeValueAsString(gate)).param("e", json.writeValueAsString(List.of(entry(r, event, extra))))
                .param("id", r.id()).param("i", r.stepIndex()).update() == 1;
    }

    public enum PersonDecision { WAIT, WITHOUT, SUBSTITUTE }

    /**
     * Owner trả lời câu hỏi "người thật vắng" (FR-11.9): chờ tới khi người đó rảnh, làm không có họ, hoặc người thay (agent khác của
     * nhóm đại diện một người đã đồng ý). Quyết định đầu tiên thắng như duyệt plan.
     */
    @Transactional
    @SuppressWarnings("unchecked")
    public Answer decidePerson(UUID workspaceId, UUID requirementId, UUID userId, PersonDecision d, String substitute, String via) {
        var r = lock(requirementId, workspaceId).orElse(null);
        if (r == null) return Answer.NOT_FOUND;
        if (!r.status().equals("waiting_owner") || !(r.state().get("person") instanceof Map<?, ?> m) || !Boolean.TRUE.equals(m.get("asked")))
            return Answer.NOT_WAITING;
        var gate = new HashMap<>((Map<String, Object>) m);
        gate.remove("asked");
        String note;
        switch (d) {
            case WAIT -> {
                gate.put("waitChosen", true);
                note = "Chờ " + gate.get("agent") + " rảnh";
            }
            case WITHOUT -> {
                gate.put("cleared", true);
                gate.put("how", "without");
                note = "Làm bước này không có " + gate.get("agent");
            }
            default -> {
                String slug = substitute == null ? "" : substitute.strip().replaceFirst("^@", "");
                boolean inTeam = slug.equals(r.leader()) || teams.roster(r.teamId()).stream().anyMatch(x -> x.slug().equals(slug));
                if (!inTeam || slug.equals(gate.get("agent")) || personOf(r.workspaceId(), slug).isEmpty()) return Answer.INVALID;
                gate = new HashMap<>(Map.of("agent", slug));
                note = "Người thay: " + slug;
            }
        }
        message(r.id(), "in", userId, null, "decision", note, null);
        setPersonState(r, d == PersonDecision.WAIT ? "waiting_person" : "active", gate, "person_decided",
                Map.of("decision", d.name().toLowerCase(Locale.ROOT), "byUserId", userId, "via", via));
        changed(r, d == PersonDecision.WAIT ? "waiting_person" : "active", r.stepIndex(), note);
        if (d != PersonDecision.WAIT) drive(r.id());
        return Answer.OK;
    }

    private record PartSummary(int running, List<String> broken) { }

    /** Chép trạng thái task vào phần việc đã xong (một lần, có điều kiện) và phát PART_FINISHED; đếm phần còn chạy / hỏng. */
    private PartSummary syncParts(Current r) {
        String plan = null;
        for (var w : db.sql("""
                SELECT p.id, p.title, coalesce(p.details, '') AS details, a.slug,
                  greatest(1, ceil(extract(epoch FROM (p.due_at - p.created_at)) / 3600))::int AS hours
                FROM requirement_parts p JOIN agents a ON a.id = p.agent_id WHERE p.requirement_id = ? AND p.status = 'waiting_person'
                ORDER BY p.created_at, p.title""").param(r.id()).query().listOfRows()) {
            String slug = (String) w.get("slug");
            if (!partPersonReady(r, slug)) continue;
            if (plan == null) plan = planText(r);
            UUID task = tasks.createForRequirement(r.workspaceId(), r.id(), slug,
                    partInput(r, plan, (String) w.get("title"), (String) w.get("details"), (Integer) w.get("hours")), Map.of());
            db.sql("UPDATE requirement_parts SET task_id = ?, status = 'running' WHERE id = ? AND status = 'waiting_person'")
                    .params(task, w.get("id")).update();
            queue.publishWorkspace(r.workspaceId(), "PART_ASSIGNED", slug, Map.of("requirementId", r.id().toString(),
                    "partId", w.get("id").toString(), "title", w.get("title"), "agent", slug, "personReady", true));
        }
        var finished = db.sql("""
                UPDATE requirement_parts p SET status = CASE t.status WHEN 'completed' THEN 'done' ELSE t.status END,
                  result = coalesce(t.result, t.error), finished_at = now()
                FROM tasks t WHERE t.id = p.task_id AND p.requirement_id = ? AND p.status = 'running' AND t.finished_at IS NOT NULL
                RETURNING p.id, p.title, p.status, (SELECT slug FROM agents WHERE id = p.agent_id) AS agent""").param(r.id()).query().listOfRows();
        for (var f : finished)
            queue.publishWorkspace(r.workspaceId(), "PART_FINISHED", (String) f.get("agent"), Map.of("requirementId", r.id().toString(),
                    "partId", f.get("id").toString(), "title", f.get("title"), "status", f.get("status")));
        int running = db.sql("SELECT count(*) FROM requirement_parts WHERE requirement_id = ? AND status IN ('running', 'waiting_person')").param(r.id())
                .query(Integer.class).single();
        // Chỉ phần của lần chia gần nhất mới quyết định bước đi tiếp: phần hỏng cũ đã được làm lại thì không chặn nữa.
        var broken = db.sql("""
                SELECT title FROM requirement_parts WHERE requirement_id = ? AND status IN ('failed', 'cancelled')
                  AND created_at >= (SELECT max(created_at) FROM requirement_parts WHERE requirement_id = ?) ORDER BY title""")
                .params(r.id(), r.id()).query(String.class).list();
        return new PartSummary(running, broken);
    }

    private String planText(Current r) {
        return db.sql("SELECT 'Plan đã duyệt:\n' || (plan->>'summary') || E'\n' || coalesce(plan->>'details', '') FROM requirements WHERE id = ? AND plan IS NOT NULL")
                .param(r.id()).query(String.class).optional().orElse("Chưa có plan.");
    }

    private String partResults(Current r) {
        var lines = db.sql("""
                SELECT '- ' || p.title || ' (' || coalesce(a.slug, '?') || ', ' || p.status || '): ' || coalesce(p.result, '')
                FROM requirement_parts p LEFT JOIN agents a ON a.id = p.agent_id WHERE p.requirement_id = ? ORDER BY p.created_at, p.title""")
                .param(r.id()).query(String.class).list();
        return lines.isEmpty() ? "(chưa có phần việc nào)" : String.join("\n", lines);
    }

    // Leader có thể dẫn nhiều nhóm (config teams của task gộp hết), nên đầu vào phải nói rõ nhóm của chính yêu cầu này.
    private String rosterSection(Current r) {
        var roster = new StringBuilder("\n\nNgười trong nhóm (agent: vai trò):\n- " + r.leader() + ": leader");
        for (var m : teams.roster(r.teamId())) roster.append("\n- ").append(m.slug()).append(": ").append(m.role());
        return roster.toString();
    }

    private String splitContext(Current r, List<String> issues) {
        var roster = "\n\n" + planText(r) + rosterSection(r);
        if (issues == null) return roster + "\n\nChia plan thành phần việc, mỗi phần giao một người (agent hoặc role).";
        return roster + "\n\nKết quả hiện tại:\n" + partResults(r) + "\n\nCần xử lý:\n" + numbered(issues)
                + "\n\nQuyết định: trả các phần cần làm lại (mỗi phần giao một người), hoặc parts rỗng để chấp nhận kết quả hiện tại.";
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
        db.sql("UPDATE requirement_parts SET status = 'cancelled', finished_at = now() WHERE requirement_id = ? AND status IN ('running', 'waiting_person')")
                .param(requirementId).update();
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
