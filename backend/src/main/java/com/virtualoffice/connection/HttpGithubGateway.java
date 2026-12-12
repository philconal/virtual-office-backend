package com.virtualoffice.connection;

import com.virtualoffice.AppProperties;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import java.net.URI;
import java.net.http.HttpRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
class HttpGithubGateway implements GithubGateway {
    private final AppProperties props;
    private final RestClient rest = RestClient.create();

    HttpGithubGateway(AppProperties props) {
        this.props = props;
    }

    @Override
    @SuppressWarnings("unchecked")
    public String login(String token) {
        var user = rest.get().uri(props.githubApiUrl() + "/user").headers(h -> h.setBearerAuth(token))
                .retrieve().body(Map.class);
        return (String) user.get("login");
    }

    @Override
    public List<ToolInfo> tools(String token) {
        var url = URI.create(props.githubMcpUrl());
        var base = url.getScheme() + "://" + url.getAuthority();
        var transport = HttpClientStreamableHttpTransport.builder(base).endpoint(url.getPath())
                .requestBuilder(HttpRequest.newBuilder().header("Authorization", "Bearer " + token)).build();
        try (var client = McpClient.sync(transport).build()) {
            client.initialize();
            var out = new ArrayList<ToolInfo>();
            String cursor = null;
            do {
                var page = client.listTools(cursor);
                page.tools().forEach(t -> out.add(new ToolInfo(t.name(), t.description(),
                        t.annotations() != null && Boolean.TRUE.equals(t.annotations().readOnlyHint()))));
                cursor = page.nextCursor();
            } while (cursor != null);
            return out;
        }
    }
}
