package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

class SchemaTest extends IntegrationTest {
    @Test void flywayCreatedAllTables() {
        List<String> tables = db.sql("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'")
                .query(String.class).list();
        assertThat(tables).contains("users", "workspaces", "workspace_members", "agents", "tasks",
                "agent_executions", "execution_events");
    }

    @Test void oneRunningExecutionPerAgent() {
        UUID ws = db.sql("INSERT INTO workspaces (name) VALUES ('w') RETURNING id").query(UUID.class).single();
        UUID agent = db.sql("""
                INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature)
                VALUES (?, 'a', 'A', 'r', 'robot', 'p', 'm', 0.2) RETURNING id""").param(ws).query(UUID.class).single();
        UUID t1 = task(ws, agent);
        UUID t2 = task(ws, agent);
        running(t1, agent);
        assertThrows(DataIntegrityViolationException.class, () -> running(t2, agent));
    }

    @Test void rejectsUnknownTaskStatus() {
        UUID ws = db.sql("INSERT INTO workspaces (name) VALUES ('w2') RETURNING id").query(UUID.class).single();
        UUID agent = db.sql("""
                INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature)
                VALUES (?, 'b', 'B', 'r', 'human', 'p', 'm', 0.2) RETURNING id""").param(ws).query(UUID.class).single();
        task(ws, agent);
        assertThrows(DataIntegrityViolationException.class,
                () -> db.sql("UPDATE tasks SET status = 'paused'").update());
    }

    private UUID task(UUID ws, UUID agent) {
        return db.sql("INSERT INTO tasks (workspace_id, agent_id, input) VALUES (?, ?, 'i') RETURNING id")
                .param(ws).param(agent).query(UUID.class).single();
    }

    private void running(UUID task, UUID agent) {
        db.sql("INSERT INTO agent_executions (task_id, agent_id, config_snapshot, status) VALUES (?, ?, '{}', 'running')")
                .param(task).param(agent).update();
    }
}
