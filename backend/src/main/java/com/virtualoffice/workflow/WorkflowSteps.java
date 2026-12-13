package com.virtualoffice.workflow;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Menu loại bước và giới hạn tuỳ chọn của quy trình (thiết kế mục 4, FR-2.1, FR-2.4). Một chỗ duy nhất: API lưu quy trình,
 * bộ máy chạy bước và trình sửa trên web đều đọc từ đây, nên thêm loại bước hay đổi giới hạn chỉ sửa file này.
 * Hình dạng bước {id, type, label, options} là hợp đồng với các task sau, chỉ được thêm, không đổi.
 */
public final class WorkflowSteps {
    public record Step(String id, String type, String label, Map<String, Object> options) { }

    /** Kiểu một tuỳ chọn. {@code def} là giá trị bộ máy dùng khi bước không ghi tuỳ chọn đó (null = không có mặc định). */
    public sealed interface Option permits Int, OneOf, Text, Labels, Flag { }

    public record Int(int min, int max, Integer def) implements Option { }

    public record OneOf(Set<String> values, String def) implements Option { }

    public record Text(int maxLength) implements Option { }

    /** Danh sách nhãn vai trò (vd "QA"); rỗng = cả nhóm. */
    public record Labels(int maxItems, int maxLength) implements Option { }

    public record Flag() implements Option { }

    // Giới hạn FR-2.4: vòng họp 1–10, số lần từ chối 1–10, hạn 1–720 giờ.
    public static final int ROUNDS_MIN = 1, ROUNDS_MAX = 10, REJECTIONS_MIN = 1, REJECTIONS_MAX = 10, HOURS_MIN = 1, HOURS_MAX = 720;
    public static final int MAX_STEPS = 30;

    private static final Labels ROLES = new Labels(20, 40);

    /** Tuỳ chọn chung mọi bước: bước cần người thật mà agent đại diện, và hạn của bước. */
    public static final Map<String, Option> COMMON = Map.of(
            "needsPerson", new Flag(),
            // Người thật bận (không phải vắng) thì agent làm thay thay vì chờ (FR-11.9).
            "agentFallback", new Flag(),
            "dueInHours", new Int(HOURS_MIN, HOURS_MAX, null));

    /** Menu loại bước v1, theo thứ tự web hiện. */
    public static final List<String> TYPES = List.of("clarify", "meeting", "plan", "approval", "assign", "review", "report");

    /** Tuỳ chọn riêng của từng loại bước (ngoài COMMON). */
    public static final Map<String, Map<String, Option>> MENU = Map.of(
            "clarify", Map.of("maxRounds", new Int(ROUNDS_MIN, ROUNDS_MAX, 5)),
            "meeting", Map.of(
                    "roundsDefault", new Int(ROUNDS_MIN, ROUNDS_MAX, 3),
                    "roundsMax", new Int(ROUNDS_MIN, ROUNDS_MAX, 6),
                    "roles", ROLES,
                    "agendaHint", new Text(500)),
            "plan", Map.of("template", new OneOf(Set.of("generic", "software"), "generic")),
            "approval", Map.of(
                    "maxRejections", new Int(REJECTIONS_MIN, REJECTIONS_MAX, 3),
                    "approvers", new OneOf(Set.of("owners"), "owners")),
            "assign", Map.of("deadlineHours", new Int(HOURS_MIN, HOURS_MAX, 24)),
            "review", Map.of("roles", ROLES),
            "report", Map.of());

    private static final Pattern ID = Pattern.compile("^[a-z0-9_-]{1,40}$");

    /** Lỗi gắn với một bước: trả 400 kèm {@code stepIndex} (từ 0) và {@code stepId} để web tô đúng bước. */
    public static class InvalidStep extends ResponseStatusException {
        public final int stepIndex;
        public final String stepId;

        public InvalidStep(int index, String id, String message) {
            super(HttpStatus.BAD_REQUEST, "Bước " + (index + 1) + (id == null ? "" : " (" + id + ")") + ": " + message);
            this.stepIndex = index;
            this.stepId = id;
        }
    }

    private WorkflowSteps() { }

    /** Kiểm FR-2.4 và trả bản chuẩn hoá (nhãn bỏ khoảng trắng thừa, options null thành rỗng). */
    public static List<Step> validate(List<Step> steps) {
        if (steps == null || steps.isEmpty() || steps.size() > MAX_STEPS)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "steps: cần 1–" + MAX_STEPS + " bước");
        var out = new ArrayList<Step>();
        var ids = new HashSet<String>();
        boolean planSeen = false;
        for (int i = 0; i < steps.size(); i++) {
            Step s = steps.get(i);
            if (s == null) throw new InvalidStep(i, null, "bước trống");
            String id = s.id();
            if (id == null || !ID.matcher(id).matches()) throw new InvalidStep(i, id, "id: 1–40 ký tự a-z, 0-9, _ hoặc -");
            if (!ids.add(id)) throw new InvalidStep(i, id, "id bị trùng");
            var allowed = s.type() == null ? null : MENU.get(s.type());
            if (allowed == null) throw new InvalidStep(i, id, "loại bước không hợp lệ, cần một trong " + String.join(", ", TYPES));
            String label = s.label() == null ? "" : s.label().strip();
            if (label.isEmpty() || label.length() > 80) throw new InvalidStep(i, id, "label: 1–80 ký tự");
            Map<String, Object> options = s.options() == null ? Map.of() : s.options();
            for (var e : options.entrySet()) {
                Option spec = allowed.containsKey(e.getKey()) ? allowed.get(e.getKey()) : COMMON.get(e.getKey());
                if (spec == null) throw new InvalidStep(i, id, "tuỳ chọn " + e.getKey() + " không dùng cho bước " + s.type());
                String err = check(spec, e.getValue());
                if (err != null) throw new InvalidStep(i, id, e.getKey() + ": " + err);
            }
            if (s.type().equals("meeting")
                    && intOption(s, "roundsDefault") > intOption(s, "roundsMax"))
                throw new InvalidStep(i, id, "roundsDefault không được lớn hơn roundsMax");
            // Duyệt cái gì nếu chưa có plan: bước approval gửi plan cho owner nên phải có plan đứng trước.
            if (s.type().equals("approval") && !planSeen) throw new InvalidStep(i, id, "approval phải đứng sau một bước plan");
            if (s.type().equals("report") && i != steps.size() - 1) throw new InvalidStep(i, id, "report phải là bước cuối");
            planSeen |= s.type().equals("plan");
            out.add(new Step(id, s.type(), label, options));
        }
        return out;
    }

    /** Giá trị số của tuỳ chọn, hoặc mặc định của menu khi bước không ghi. Gọi sau validate. */
    public static int intOption(Step s, String key) {
        Object v = s.options() == null ? null : s.options().get(key);
        if (v instanceof Number n) return n.intValue();
        var spec = MENU.get(s.type()).containsKey(key) ? MENU.get(s.type()).get(key) : COMMON.get(key);
        if (spec instanceof Int(int min, int max, Integer def) && def != null) return def;
        throw new IllegalArgumentException("no default for " + s.type() + "." + key);
    }

    private static String check(Option spec, Object v) {
        return switch (spec) {
            // Jackson đọc 3.5 thành Double: chỉ nhận số nguyên thật, không làm tròn ngầm.
            case Int(int min, int max, Integer def) -> (v instanceof Integer || v instanceof Long)
                    && ((Number) v).longValue() >= min && ((Number) v).longValue() <= max ? null : "cần số nguyên " + min + "–" + max;
            case OneOf(Set<String> values, String def) -> v instanceof String str && values.contains(str) ? null : "cần một trong " + String.join(", ", values);
            case Text(int max) -> v instanceof String t && t.length() <= max ? null : "chuỗi tối đa " + max + " ký tự";
            case Labels(int maxItems, int maxLength) -> v instanceof List<?> l && l.size() <= maxItems
                    && l.stream().allMatch(x -> x instanceof String t && !t.isBlank() && t.length() <= maxLength)
                    ? null : "tối đa " + maxItems + " nhãn, mỗi nhãn 1–" + maxLength + " ký tự";
            case Flag() -> v instanceof Boolean ? null : "cần true hoặc false";
        };
    }
}
