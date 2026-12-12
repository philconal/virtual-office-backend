package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.auth.TokenService;
import com.virtualoffice.workflow.Workflows;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

class WorkflowApiTest extends IntegrationTest {
    @Autowired TokenService tokens;
    @Autowired Workflows workflows;
    String owner, member;
    UUID ws;

    // Workspace riêng cho test này, để không phụ thuộc dữ liệu test khác dùng chung Postgres.
    @BeforeEach void setUp() {
        clean();
        owner = login();
        ws = UUID.fromString(JsonPath.read(post("/api/workspaces", Map.of("name", "wf-test"), owner).getBody(), "$.id"));
        UUID memberId = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES ('wf-m@x.com', 'x', 'm') RETURNING id")
                .query(UUID.class).single();
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'member')").params(ws, memberId).update();
        member = tokens.issue(memberId).token();
    }

    @AfterEach void clean() {
        db.sql("DELETE FROM workspaces WHERE name IN ('wf-test', 'wf-legacy')").update();
        db.sql("DELETE FROM users WHERE email = 'wf-m@x.com'").update();
    }

    private ResponseEntity<String> call(HttpMethod m, String path, Object body, String token) {
        return exchange(m, path, body, token, ws);
    }

    private static Map<String, Object> step(String id, String type, Map<String, Object> options) {
        var step = new HashMap<String, Object>(Map.of("id", id, "label", "Bước " + id, "options", options));
        step.put("type", type);
        return step;
    }

    private static Map<String, Object> wf(String name, List<Map<String, Object>> steps) {
        return Map.of("name", name, "steps", steps);
    }

    private String create(List<Map<String, Object>> steps) {
        var res = call(HttpMethod.POST, "/api/workflows", wf("Mine", steps), owner);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        return JsonPath.read(res.getBody(), "$.id");
    }

    @Test void newWorkspaceHasBothTemplatesAndTheyPassValidation() {
        var list = call(HttpMethod.GET, "/api/workflows", null, owner);
        assertThat(JsonPath.<List<String>>read(list.getBody(), "$[*].name")).containsExactly("Software feature", "Business request");
        assertThat(JsonPath.<List<String>>read(list.getBody(), "$[0].steps[*].type"))
                .containsExactly("clarify", "meeting", "plan", "approval", "assign", "review", "report");
        assertThat(JsonPath.<List<String>>read(list.getBody(), "$[1].steps[*].type"))
                .containsExactly("clarify", "meeting", "plan", "approval", "assign", "report");
        // Lưu lại đúng nội dung mẫu qua API: mẫu phải qua được chính phần kiểm của nó.
        for (int i = 0; i < 2; i++) {
            String id = JsonPath.read(list.getBody(), "$[" + i + "].id");
            var put = call(HttpMethod.PUT, "/api/workflows/" + id,
                    wf(JsonPath.read(list.getBody(), "$[" + i + "].name"), JsonPath.read(list.getBody(), "$[" + i + "].steps")), owner);
            assertThat(put.getStatusCode().value()).as(put.getBody()).isEqualTo(200);
        }
    }

    @Test void existingWorkspaceGetsTemplatesOnceAtStartupSeed() {
        UUID legacy = db.sql("INSERT INTO workspaces (name) VALUES ('wf-legacy') RETURNING id").query(UUID.class).single();
        assertThat(workflows.seedMissingTemplates()).isGreaterThanOrEqualTo(1);
        assertThat(workflows.seedMissingTemplates()).isZero();
        assertThat(db.sql("SELECT count(*) FROM workflows WHERE workspace_id = ?").param(legacy).query(Long.class).single()).isEqualTo(2);
    }

    @Test void editCreatesNewVersionAndKeepsOldOne() {
        String id = create(List.of(step("p", "plan", Map.of()), step("r", "report", Map.of())));
        var put = call(HttpMethod.PUT, "/api/workflows/" + id,
                wf("Mine v2", List.of(step("p", "plan", Map.of()), step("a", "approval", Map.of("maxRejections", 2)),
                        step("r", "report", Map.of()))), owner);
        assertThat(put.getStatusCode().value()).as(put.getBody()).isEqualTo(200);
        assertThat(JsonPath.<Integer>read(put.getBody(), "$.version")).isEqualTo(2);
        assertThat(JsonPath.<String>read(put.getBody(), "$.name")).isEqualTo("Mine v2");

        var versions = call(HttpMethod.GET, "/api/workflows/" + id + "/versions", null, owner);
        assertThat(JsonPath.<List<Integer>>read(versions.getBody(), "$[*].version")).containsExactly(2, 1);
        assertThat(JsonPath.<List<String>>read(versions.getBody(), "$[1].steps[*].id")).containsExactly("p", "r");
        assertThat(JsonPath.<List<String>>read(versions.getBody(), "$[0].steps[*].id")).containsExactly("p", "a", "r");
        assertThat(JsonPath.<String>read(versions.getBody(), "$[1].id")).isNotEqualTo(JsonPath.read(versions.getBody(), "$[0].id"));
    }

    @Test void invalidSaveReturns400WithFailingStep() {
        String id = create(List.of(step("p", "plan", Map.of()), step("r", "report", Map.of())));
        var cases = new HashMap<String, List<Map<String, Object>>>();
        cases.put("1:a", List.of(step("p", "plan", Map.of()), step("a", "approval", Map.of("maxRejections", 11))));
        cases.put("0:a", List.of(step("a", "approval", Map.of()), step("p", "plan", Map.of())));
        cases.put("0:r", List.of(step("r", "report", Map.of()), step("p", "plan", Map.of())));
        cases.put("1:x", List.of(step("p", "plan", Map.of()), step("x", "dance", Map.of())));
        cases.put("0:m", List.of(step("m", "meeting", Map.of("roundsMax", 0))));
        cases.put("1:as", List.of(step("p", "plan", Map.of()), step("as", "assign", Map.of("dueInHours", 721))));
        cases.put("1:as2", List.of(step("p", "plan", Map.of()), step("as2", "assign", Map.of("deadlineHours", 2.5))));
        cases.put("0:c", List.of(step("c", "clarify", Map.of("roles", List.of("QA")))));
        cases.put("1:p", List.of(step("p", "plan", Map.of()), step("p", "report", Map.of())));
        cases.put("0:n", List.of(step("n", null, Map.of())));
        var nullOption = new HashMap<String, Object>();
        nullOption.put("template", null);
        cases.put("0:t", List.of(step("t", "plan", nullOption)));
        cases.forEach((expect, steps) -> {
            String[] e = expect.split(":");
            var res = call(HttpMethod.PUT, "/api/workflows/" + id, wf("Bad", steps), owner);
            assertThat(res.getStatusCode().value()).as(expect + " " + res.getBody()).isEqualTo(400);
            assertThat(JsonPath.<Integer>read(res.getBody(), "$.stepIndex")).as(expect).isEqualTo(Integer.parseInt(e[0]));
            assertThat(JsonPath.<String>read(res.getBody(), "$.stepId")).as(expect).isEqualTo(e[1]);
            assertThat(JsonPath.<String>read(res.getBody(), "$.error")).startsWith("Bước " + (Integer.parseInt(e[0]) + 1));
        });
        assertThat(call(HttpMethod.POST, "/api/workflows", wf("Empty", List.of()), owner).getStatusCode().value()).isEqualTo(400);
        // Lưu sai không được tạo phiên bản nào.
        assertThat(JsonPath.<Integer>read(call(HttpMethod.GET, "/api/workflows/" + id, null, owner).getBody(), "$.version")).isEqualTo(1);
    }

    @Test void archiveHidesFromListButKeepsVersions() {
        String id = create(List.of(step("p", "plan", Map.of())));
        assertThat(call(HttpMethod.DELETE, "/api/workflows/" + id, null, owner).getStatusCode().value()).isEqualTo(204);
        assertThat(JsonPath.<List<String>>read(call(HttpMethod.GET, "/api/workflows", null, owner).getBody(), "$[*].id")).doesNotContain(id);
        assertThat(JsonPath.<String>read(call(HttpMethod.GET, "/api/workflows/" + id, null, owner).getBody(), "$.archivedAt")).isNotNull();
        assertThat(call(HttpMethod.PUT, "/api/workflows/" + id, wf("x", List.of(step("p", "plan", Map.of()))), owner)
                .getStatusCode().value()).isEqualTo(404);
    }

    @Test void memberGets403() {
        String id = create(List.of(step("p", "plan", Map.of())));
        var body = wf("x", List.of(step("p", "plan", Map.of())));
        for (var res : List.of(call(HttpMethod.GET, "/api/workflows", null, member),
                call(HttpMethod.GET, "/api/workflows/" + id, null, member),
                call(HttpMethod.GET, "/api/workflows/" + id + "/versions", null, member),
                call(HttpMethod.POST, "/api/workflows", body, member),
                call(HttpMethod.PUT, "/api/workflows/" + id, body, member),
                call(HttpMethod.DELETE, "/api/workflows/" + id, null, member)))
            assertThat(res.getStatusCode().value()).isEqualTo(403);
    }

    @Test void otherWorkspaceCannotSeeWorkflow() {
        String id = create(List.of(step("p", "plan", Map.of())));
        assertThat(exchange(HttpMethod.GET, "/api/workflows/" + id, null, owner, null).getStatusCode().value()).isEqualTo(404);
    }
}
