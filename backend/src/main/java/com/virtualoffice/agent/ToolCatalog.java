package com.virtualoffice.agent;

import com.virtualoffice.connection.Connections;
import com.virtualoffice.connection.GithubGateway;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
public class ToolCatalog {
    public record Builtin(String name, String description, boolean readOnly, String requires) { }

    public record ConnectionTools(UUID id, String name, String kind, List<GithubGateway.ToolInfo> tools) { }

    public record Catalog(List<Builtin> builtin, List<ConnectionTools> connections) { }

    static final List<Builtin> BUILTIN = List.of(
            new Builtin("list_dir", "Liệt kê thư mục trong workspace (chỉ đọc)", true, null),
            new Builtin("grep", "Tìm theo regex trong file (chỉ đọc)", true, null),
            new Builtin("read_file", "Đọc file văn bản (chỉ đọc)", true, null),
            new Builtin("web_search", "Tìm kiếm web (cần model Anthropic)", true, "anthropic"),
            new Builtin("delegate", "Giao việc con cho agent khác", false, null),
            new Builtin("status_overview", "Đọc trạng thái tổng quát các nhóm (không đọc nội dung)", true, null));

    public static final List<String> MODELS = List.of("demo", "ollama:qwen3", "ollama:llama3.2",
            "anthropic:claude-sonnet-5-5", "anthropic:claude-opus-5-5");

    private final Connections connections;

    ToolCatalog(Connections connections) {
        this.connections = connections;
    }

    public Catalog of(UUID workspaceId) {
        return new Catalog(BUILTIN, connections.list(workspaceId).stream().filter(c -> c.kind().equals("github")).map(c -> new ConnectionTools(c.id(), c.name(), c.kind(),
                connections.catalog(workspaceId, c.id()).stream()
                        .map(t -> new GithubGateway.ToolInfo(c.kind() + "." + t.name(), t.description(), t.readOnly())).toList())).toList());
    }
}
