package com.virtualoffice.requirement;

import com.virtualoffice.team.Teams;
import com.virtualoffice.telegram.Telegram;
import com.virtualoffice.telegram.TelegramHandler;
import com.virtualoffice.workflow.WorkflowSteps;
import com.virtualoffice.workflow.Workflows;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Tin vào Telegram cho yêu cầu (FR-9.5): trả lời câu hỏi làm rõ và {@code /new}. Chỉ owner đã liên kết tới được đây (FR-9.3). */
class TelegramRequirementHandlers {
    private TelegramRequirementHandlers() { }

    /** Owner reply vào câu hỏi làm rõ của bot: ref của tin đó mang requirementId + vòng hỏi. */
    @Component
    @Order(10)
    static class ClarifyReply implements TelegramHandler {
        private final RequirementEngine engine;
        private final Telegram telegram;

        ClarifyReply(RequirementEngine engine, Telegram telegram) {
            this.engine = engine;
            this.telegram = telegram;
        }

        @Override
        public boolean handle(Inbound in) {
            if (in.text() == null || !"clarify".equals(in.ref().get("kind")) || !(in.ref().get("requirementId") instanceof String id))
                return false;
            Integer round = in.ref().get("round") instanceof Number n ? n.intValue() : null;
            var result = engine.answer(in.workspaceId(), UUID.fromString(id), in.userId(), in.text().strip(), "telegram", in.messageId(), round);
            telegram.reply(in, result == RequirementEngine.Answer.OK
                    ? "Đã ghi câu trả lời, leader sẽ xem lại yêu cầu."
                    : "Câu hỏi này đã có người trả lời hoặc yêu cầu không còn chờ trả lời.", null, null);
            return true;
        }
    }

    /**
     * Nút dưới tin plan ({@code p:<id>:<lần gửi>:<a|r|c|m|x>}) và reply bằng lời vào tin plan (góp ý) hoặc tin "làm tiếp thế
     * nào" (sửa yêu cầu). Quyết định đến sau nhận "đã có người quyết định" (FR-6.3).
     */
    @Component
    @Order(15)
    static class PlanDecision implements TelegramHandler {
        private final RequirementEngine engine;
        private final Telegram telegram;

        PlanDecision(RequirementEngine engine, Telegram telegram) {
            this.engine = engine;
            this.telegram = telegram;
        }

        @Override
        public boolean handle(Inbound in) {
            if (in.callbackData() != null && in.callbackData().startsWith("p:")) {
                String[] p = in.callbackData().split(":");
                if (p.length != 4) return false;
                if (p[3].equals("c")) {
                    telegram.reply(in, "Reply vào tin plan với góp ý của bạn.", null, null);
                    return true;
                }
                var d = switch (p[3]) {
                    case "a" -> RequirementEngine.Decision.APPROVE;
                    case "r" -> RequirementEngine.Decision.REJECT;
                    case "m" -> RequirementEngine.Decision.RESTART;
                    case "x" -> RequirementEngine.Decision.CANCEL;
                    default -> null;
                };
                if (d == null) return false;
                UUID id;
                int attempt;
                try {
                    id = UUID.fromString(p[1]);
                    attempt = Integer.parseInt(p[2]);
                } catch (IllegalArgumentException e) {
                    return false;
                }
                respond(in, engine.decide(in.workspaceId(), id, in.userId(), d, null, "telegram", attempt), d);
                return true;
            }
            Object kind = in.ref().get("kind");
            if (in.text() == null || !(in.ref().get("requirementId") instanceof String id) || !("plan".equals(kind) || "plan_stuck".equals(kind)))
                return false;
            var d = "plan".equals(kind) ? RequirementEngine.Decision.COMMENT : RequirementEngine.Decision.REVISE;
            Integer attempt = in.ref().get("attempt") instanceof Number n ? n.intValue() : null;
            respond(in, engine.decide(in.workspaceId(), UUID.fromString(id), in.userId(), d, in.text().strip(), "telegram", attempt), d);
            return true;
        }

        private void respond(Inbound in, RequirementEngine.Answer a, RequirementEngine.Decision d) {
            telegram.reply(in, a != RequirementEngine.Answer.OK ? "Đã có người quyết định, hoặc yêu cầu không còn chờ quyết định này."
                    : switch (d) {
                        case APPROVE -> "Đã duyệt plan.";
                        case REJECT -> "Đã từ chối plan, leader sẽ viết lại.";
                        case COMMENT -> "Đã gửi góp ý, leader sẽ viết lại plan.";
                        case RESTART -> "Nhóm sẽ họp lại từ đầu.";
                        case REVISE -> "Đã ghi yêu cầu sửa, leader sẽ viết lại plan.";
                        case CANCEL -> "Đã huỷ yêu cầu.";
                    }, null, null);
        }
    }

    /** Nút dưới tin "người thật vắng" ({@code n:<id>:w|x}) và reply bằng tên agent của người thay (FR-11.9). */
    @Component
    @Order(16)
    static class PersonDecision implements TelegramHandler {
        private final RequirementEngine engine;
        private final Telegram telegram;

        PersonDecision(RequirementEngine engine, Telegram telegram) {
            this.engine = engine;
            this.telegram = telegram;
        }

        @Override
        public boolean handle(Inbound in) {
            UUID id;
            RequirementEngine.PersonDecision d;
            String agent = null;
            try {
                if (in.callbackData() != null && in.callbackData().startsWith("n:")) {
                    String[] p = in.callbackData().split(":");
                    if (p.length != 3) return false;
                    id = UUID.fromString(p[1]);
                    d = switch (p[2]) {
                        case "w" -> RequirementEngine.PersonDecision.WAIT;
                        case "x" -> RequirementEngine.PersonDecision.WITHOUT;
                        default -> null;
                    };
                    if (d == null) return false;
                } else if (in.text() != null && "person".equals(in.ref().get("kind")) && in.ref().get("requirementId") instanceof String r) {
                    id = UUID.fromString(r);
                    d = RequirementEngine.PersonDecision.SUBSTITUTE;
                    agent = in.text().strip();
                } else {
                    return false;
                }
            } catch (IllegalArgumentException e) {
                return false;
            }
            telegram.reply(in, switch (engine.decidePerson(in.workspaceId(), id, in.userId(), d, agent, "telegram")) {
                case OK -> switch (d) {
                    case WAIT -> "Sẽ chờ người đó rảnh rồi làm tiếp.";
                    case WITHOUT -> "Nhóm làm tiếp bước này không có người đó.";
                    case SUBSTITUTE -> "Đã chọn người thay: " + agent + ".";
                };
                case INVALID -> "Người thay phải là agent khác trong nhóm, đại diện một người đã đồng ý. Reply lại với tên agent.";
                default -> "Đã có người quyết định, hoặc yêu cầu không còn chờ quyết định này.";
            }, null, null);
            return true;
        }
    }

    /**
     * {@code /new <nhóm> <nội dung>} (FR-3.1, FR-9.5). Tên nhóm có thể có dấu cách, nên lấy nhóm có tên dài nhất khớp đầu
     * câu (không phân biệt hoa thường). Kiểm nhóm đủ người trước khi tạo: lỗi trong {@link Requirements#create} (transaction
     * chung với update) sẽ huỷ cả tin trả lời, owner không biết vì sao.
     */
    @Component
    @Order(20)
    static class NewRequirement implements TelegramHandler {
        static final String USAGE = "Cách giao yêu cầu: /new <tên nhóm> <nội dung>. Dòng đầu của nội dung là tiêu đề.";

        private final Requirements requirements;
        private final RequirementEngine engine;
        private final Teams teams;
        private final Workflows workflows;
        private final Telegram telegram;
        private final JdbcClient db;

        NewRequirement(Requirements requirements, RequirementEngine engine, Teams teams, Workflows workflows, Telegram telegram, JdbcClient db) {
            this.requirements = requirements;
            this.engine = engine;
            this.teams = teams;
            this.workflows = workflows;
            this.telegram = telegram;
            this.db = db;
        }

        @Override
        public boolean handle(Inbound in) {
            if (in.text() == null || !(in.text().equals("/new") || in.text().startsWith("/new ") || in.text().startsWith("/new\n")))
                return false;
            String rest = in.text().substring(4).strip();
            var all = db.sql("SELECT id, name, workflow_id FROM teams WHERE workspace_id = ? AND archived_at IS NULL ORDER BY name")
                    .param(in.workspaceId()).query().listOfRows();
            Map<String, Object> team = null;
            String lower = rest.toLowerCase(Locale.ROOT);
            for (var t : all) {
                String name = ((String) t.get("name")).toLowerCase(Locale.ROOT);
                boolean match = lower.startsWith(name) && (lower.length() == name.length() || Character.isWhitespace(lower.charAt(name.length())));
                if (match && (team == null || name.length() > ((String) team.get("name")).length())) team = t;
            }
            if (team == null) {
                var names = all.stream().map(t -> (String) t.get("name")).toList();
                telegram.reply(in, (rest.isEmpty() ? "" : "Không tìm thấy nhóm. ") + USAGE
                        + (names.isEmpty() ? "\nWorkspace chưa có nhóm nào." : "\nCác nhóm: " + String.join(", ", names)), null, null);
                return true;
            }
            String content = rest.substring(((String) team.get("name")).length()).strip();
            if (content.isEmpty() || content.length() > 20000) {
                telegram.reply(in, content.isEmpty() ? USAGE : "Nội dung tối đa 20000 ký tự.", null, null);
                return true;
            }
            UUID teamId = (UUID) team.get("id");
            try {
                Teams.requireStaffed(workflows.get(in.workspaceId(), (UUID) team.get("workflow_id")).steps(),
                        teams.roster(teamId).stream().map(Teams.RosterEntry::role).toList());
            } catch (WorkflowSteps.InvalidStep e) {
                telegram.reply(in, "Nhóm chưa chạy được quy trình: " + e.getReason(), null, null);
                return true;
            }
            String firstLine = content.lines().findFirst().orElse(content).strip();
            String title = firstLine.length() <= 200 ? firstLine : firstLine.substring(0, 199) + "…";
            var r = requirements.create(in.workspaceId(), in.userId(), teamId, title, content);
            // FR-9.6: hội thoại yêu cầu ghi rõ owner nào giao, qua kênh nào.
            engine.message(r.id(), "in", in.userId(), null, "note", "Giao yêu cầu qua Telegram", in.messageId());
            telegram.reply(in, "Đã giao yêu cầu \"" + title + "\" cho nhóm " + team.get("name") + ".", null,
                    Map.of("requirementId", r.id().toString()));
            return true;
        }
    }
}
