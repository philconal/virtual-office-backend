package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.requirement.RequirementEngine;
import com.virtualoffice.requirement.Tracker;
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

/** Bước và phần việc cần người thật (VIRT-76; FR-11.8, FR-11.9), trạng thái người do provider giả ghi thẳng vào person_status. */
class NeedsPersonApiTest extends IntegrationTest {
    @Autowired RequirementEngine engine;
    @Autowired Tracker tracker;
    String owner;
    UUID ws, connection;

    @BeforeEach void setUp() {
        clean();
        owner = login();
        ws = UUID.fromString(JsonPath.read(post("/api/workspaces", Map.of("name", "person-test"), owner).getBody(), "$.id"));
        for (var a : List.of(List.of("plead", "Lead"), List.of("pdev", "Dev"), List.of("pdev2", "Dev")))
            db.sql("""
                    INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature)
                    VALUES (?, ?, ?, ?, 'robot', 'p', 'demo', 0.5)""").params(ws, a.get(0), "Agent " + a.get(0), a.get(1)).update();
        connection = db.sql("""
                INSERT INTO connections (workspace_id, kind, name, credentials, meta) VALUES (?, 'microsoft', 'M365', '\\x00', '{"fake": true}')
                RETURNING id""").param(ws).query(UUID.class).single();
    }

    @AfterEach void clean() {
        db.sql("DELETE FROM agent_executions WHERE task_id IN (SELECT id FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name = 'person-test'))").update();
        db.sql("DELETE FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name = 'person-test')").update();
        db.sql("DELETE FROM workspaces WHERE name = 'person-test'").update();
    }

    private ResponseEntity<String> call(HttpMethod m, String path, Object body) {
        return exchange(m, path, body, owner, ws);
    }

    /** Agent {@code slug} đại diện một người đã đồng ý, đang ở trạng thái {@code availability}. */
    private void person(String slug, String availability) {
        db.sql("""
                INSERT INTO person_links (agent_id, workspace_id, connection_id, aad_object_id, email, display_name, consent,
                  consent_token_hash, consent_expires_at, consented_at)
                SELECT id, workspace_id, ?, ?, ? || '@x.com', 'Người ' || slug, 'accepted', ?, now() + interval '7 days', now()
                FROM agents WHERE workspace_id = ? AND slug = ?
                ON CONFLICT (agent_id) DO NOTHING""")
                .params(connection, UUID.randomUUID().toString(), slug, UUID.randomUUID().toString(), ws, slug).update();
        db.sql("""
                INSERT INTO person_status (agent_id, availability, busy_until) SELECT id, ?, now() + interval '1 hour'
                FROM agents WHERE workspace_id = ? AND slug = ?
                ON CONFLICT (agent_id) DO UPDATE SET availability = excluded.availability, busy_until = excluded.busy_until""")
                .params(availability, ws, slug).update();
    }

    private UUID requirement(List<Map<String, Object>> steps) {
        var wf = call(HttpMethod.POST, "/api/workflows", Map.of("name", "Flow " + UUID.randomUUID(), "steps", steps));
        assertThat(wf.getStatusCode().value()).as(wf.getBody()).isEqualTo(201);
        var team = call(HttpMethod.POST, "/api/teams", Map.of("name", "Core " + UUID.randomUUID(), "leader", "plead",
                "members", List.of("pdev", "pdev2"), "workflowId", JsonPath.read(wf.getBody(), "$.id")));
        assertThat(team.getStatusCode().value()).as(team.getBody()).isEqualTo(201);
        var res = call(HttpMethod.POST, "/api/requirements", Map.of("teamId", JsonPath.read(team.getBody(), "$.id"), "title", "Ví", "body", "x"));
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        return UUID.fromString(JsonPath.read(res.getBody(), "$.id"));
    }

    /** Bước clarify cần người của leader, rồi report. */
    private UUID clarifyNeedingPerson(Map<String, Object> extra) {
        var options = new HashMap<String, Object>(Map.of("needsPerson", true));
        options.putAll(extra);
        return requirement(List.of(Map.of("id", "c", "type", "clarify", "label", "Làm rõ", "options", options),
                Map.of("id", "r", "type", "report", "label", "Báo cáo", "options", Map.of())));
    }

    private long leaderTasks(UUID req) {
        return db.sql("SELECT count(*) FROM tasks t JOIN agents a ON a.id = t.agent_id WHERE t.requirement_id = ? AND a.slug = 'plead'")
                .param(req).query(Long.class).single();
    }

    private String detail(UUID id) {
        return call(HttpMethod.GET, "/api/requirements/" + id, null).getBody();
    }

    private String status(UUID id) {
        return JsonPath.read(detail(id), "$.status");
    }

    private ResponseEntity<String> decide(UUID id, String decision, String agent) {
        var body = new HashMap<String, Object>(Map.of("decision", decision));
        if (agent != null) body.put("agent", agent);
        return call(HttpMethod.POST, "/api/requirements/" + id + "/person/decision", body);
    }

    @Test void availableOrUnlinkedPersonLetsTheStepRun() {
        UUID noPerson = clarifyNeedingPerson(Map.of());
        assertThat(leaderTasks(noPerson)).isEqualTo(1);
        person("plead", "available");
        UUID available = clarifyNeedingPerson(Map.of());
        assertThat(leaderTasks(available)).isEqualTo(1);
        assertThat(JsonPath.<String>read(detail(available), "$.person.availability")).isEqualTo("available");
    }

    @Test void busyPersonWaitsWithoutMessagingThemThenTheStepRunsWhenFree() {
        person("plead", "in_meeting");
        UUID id = clarifyNeedingPerson(Map.of());
        assertThat(status(id)).isEqualTo("waiting_person");
        assertThat(leaderTasks(id)).isZero();
        assertThat(JsonPath.<String>read(detail(id), "$.person.name")).isEqualTo("Người plead");
        assertThat(JsonPath.<String>read(detail(id), "$.person.busyUntil")).isNotNull();
        engine.sweep(); // vẫn bận: không ghi thêm lịch sử
        assertThat(JsonPath.<List<Object>>read(detail(id), "$.history[?(@.event == 'waiting_person')]")).hasSize(1);

        person("plead", "available");
        engine.sweep();
        assertThat(status(id)).isEqualTo("active");
        assertThat(leaderTasks(id)).isEqualTo(1);
    }

    @Test void busyPersonWithAgentFallbackLetsTheAgentWork() {
        person("plead", "dnd");
        UUID id = clarifyNeedingPerson(Map.of("agentFallback", true));
        assertThat(status(id)).isEqualTo("active");
        assertThat(leaderTasks(id)).isEqualTo(1);
        assertThat(JsonPath.<List<String>>read(call(HttpMethod.GET, "/api/requirements/" + id + "/messages", null).getBody(), "$[*].text"))
                .contains("Người plead đang bận, agent plead làm thay bước này.");
    }

    @Test void absentPersonAsksTheOwnerWhoChoosesToWait() {
        person("plead", "out_of_office");
        UUID id = clarifyNeedingPerson(Map.of());
        assertThat(status(id)).isEqualTo("waiting_owner");
        assertThat(JsonPath.<List<String>>read(call(HttpMethod.GET, "/api/requirements/" + id + "/messages", null).getBody(), "$[*].text"))
                .anySatisfy(t -> assertThat(t).contains("Người plead", "out_of_office", "người thay"));
        assertThat(decide(id, "WAIT", null).getStatusCode().value()).isEqualTo(200);
        assertThat(decide(id, "WITHOUT", null).getStatusCode().value()).isEqualTo(409); // đã có người quyết định
        assertThat(status(id)).isEqualTo("waiting_person");
        engine.sweep(); // đã chọn chờ: vắng tiếp thì chờ tiếp, không hỏi lại
        assertThat(status(id)).isEqualTo("waiting_person");
        person("plead", "available");
        engine.sweep();
        assertThat(leaderTasks(id)).isEqualTo(1);
    }

    @Test void absentPersonWithoutThemOrWithASubstitute() {
        person("plead", "offline");
        UUID without = clarifyNeedingPerson(Map.of());
        assertThat(decide(without, "WITHOUT", null).getStatusCode().value()).isEqualTo(200);
        assertThat(leaderTasks(without)).isEqualTo(1);

        UUID substitute = clarifyNeedingPerson(Map.of());
        assertThat(decide(substitute, "SUBSTITUTE", "pdev").getStatusCode().value()).isEqualTo(400); // pdev không đại diện ai
        person("pdev", "busy");
        assertThat(decide(substitute, "SUBSTITUTE", "@pdev").getStatusCode().value()).isEqualTo(200);
        assertThat(status(substitute)).isEqualTo("waiting_person"); // người thay đang bận: chờ người thay
        assertThat(JsonPath.<String>read(detail(substitute), "$.person.agent")).isEqualTo("pdev");
        person("pdev", "available");
        engine.sweep();
        assertThat(leaderTasks(substitute)).isEqualTo(1);
    }

    @Test void aPartNeedingABusyPersonWaitsThenIsAssigned() {
        UUID id = requirement(List.of(Map.of("id", "as", "type", "assign", "label", "Chia việc", "options", Map.of()),
                Map.of("id", "r", "type", "report", "label", "Báo cáo", "options", Map.of())));
        person("pdev", "busy");
        UUID split = db.sql("SELECT CAST(step_state->>'taskId' AS uuid) FROM requirements WHERE id = ?").param(id).query(UUID.class).single();
        UUID exec = db.sql("UPDATE agent_executions SET status = 'running', worker_id = 'w-p', claimed_at = now(), attempts = 1 WHERE task_id = ? RETURNING id")
                .param(split).query(UUID.class).single();
        postInternal("/internal/executions/" + exec + "/events", Map.of("workerId", "w-p", "type", "TASK_COMPLETED", "payload", Map.of("result", """
                {"parts": [{"title": "Phỏng vấn khách", "details": "", "role": null, "agent": "pdev", "dueInHours": 2, "needsPerson": true},
                           {"title": "API", "details": "", "role": null, "agent": "pdev2", "dueInHours": 2, "needsPerson": true}]}""")));
        var parts = call(HttpMethod.GET, "/api/requirements/" + id + "/parts", null).getBody();
        assertThat(JsonPath.<List<String>>read(parts, "$[?(@.title == 'Phỏng vấn khách')].status")).containsExactly("waiting_person");
        assertThat(JsonPath.<List<String>>read(parts, "$[?(@.title == 'API')].status")).containsExactly("running"); // pdev2 không đại diện ai

        person("pdev", "available");
        engine.sweep();
        parts = call(HttpMethod.GET, "/api/requirements/" + id + "/parts", null).getBody();
        assertThat(JsonPath.<List<String>>read(parts, "$[*].status")).containsOnly("running");
    }

    @Test void trackerAlertsWhenThePersonIsUnavailablePastTheStepDue() {
        person("plead", "busy");
        UUID id = clarifyNeedingPerson(Map.of("dueInHours", 1));
        tracker.scan();
        assertThat(db.sql("SELECT count(*) FROM tracker_alerts WHERE requirement_id = ?").param(id).query(Long.class).single()).isZero();
        db.sql("UPDATE requirements SET updated_at = now() - interval '2 hours' WHERE id = ?").param(id).update();
        tracker.scan();
        assertThat(db.sql("SELECT kind FROM tracker_alerts WHERE requirement_id = ?").param(id).query(String.class).list())
                .containsExactly("person_unavailable");
    }
}
