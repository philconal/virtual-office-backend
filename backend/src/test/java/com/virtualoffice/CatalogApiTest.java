package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.connection.Crypto;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class CatalogApiTest extends IntegrationTest {
    @Autowired Crypto crypto;

    @AfterEach void reset() {
        db.sql("DELETE FROM connections").update();
    }

    @Test void builtinsListed() {
        var body = get("/api/tools", login()).getBody();
        assertThat(JsonPath.<List<String>>read(body, "$.builtin[*].name"))
                .containsExactly("list_dir", "grep", "read_file", "web_search", "delegate", "status_overview");
        assertThat(JsonPath.<List<String>>read(body, "$.builtin[?(@.name=='web_search')].requires")).containsExactly("anthropic");
        assertThat(JsonPath.<List<Boolean>>read(body, "$.builtin[?(@.name=='delegate')].readOnly")).containsExactly(false);
        assertThat(JsonPath.<List<String>>read(body, "$.builtin[?(@.name=='grep')].description")).containsExactly("Tìm theo regex trong file (chỉ đọc)");
        assertThat(get("/api/tools", null).getStatusCode().value()).isEqualTo(401);
    }

    @Test void connectionToolsGrouped() {
        UUID ws = db.sql("SELECT id FROM workspaces ORDER BY created_at LIMIT 1").query(UUID.class).single();
        UUID c = db.sql("INSERT INTO connections (workspace_id, kind, name, credentials, tool_catalog) VALUES (?, 'github', 'gh', ?, CAST(? AS jsonb)) RETURNING id")
                .params(ws, crypto.encrypt("t"), "[{\"name\":\"get_file_contents\",\"description\":\"r\",\"readOnly\":true},{\"name\":\"create_pull_request_review\",\"description\":\"w\",\"readOnly\":false}]")
                .query(UUID.class).single();
        var body = get("/api/tools", login()).getBody();
        assertThat(JsonPath.<String>read(body, "$.connections[0].id")).isEqualTo(c.toString());
        assertThat(JsonPath.<String>read(body, "$.connections[0].kind")).isEqualTo("github");
        assertThat(JsonPath.<List<String>>read(body, "$.connections[0].tools[*].name"))
                .containsExactly("github.get_file_contents", "github.create_pull_request_review");
    }

    @Test void modelsSuggested() {
        assertThat(JsonPath.<List<String>>read(get("/api/models", login()).getBody(), "$")).contains("demo", "ollama:qwen3");
    }
}
