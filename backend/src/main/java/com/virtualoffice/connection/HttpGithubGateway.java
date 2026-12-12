package com.virtualoffice.connection;

import com.virtualoffice.AppProperties;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
class HttpGithubGateway implements GithubGateway {
    private final AppProperties props;
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_PAGES = 50;

    private final RestClient rest;

    HttpGithubGateway(AppProperties props) {
        this.props = props;
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(TIMEOUT).build());
        factory.setReadTimeout(TIMEOUT);
        this.rest = RestClient.builder().requestFactory(factory).build();
    }

    @Override
    @SuppressWarnings("unchecked")
    public String login(String token) {
        var user = rest.get().uri(props.githubApiUrl() + "/user").headers(h -> h.setBearerAuth(token))
                .retrieve().body(Map.class);
        return user == null ? null : (String) user.get("login");
    }

    @Override
    public List<ToolInfo> tools(String token) {
        var url = URI.create(props.githubMcpUrl());
        var base = url.getScheme() + "://" + url.getAuthority();
        var transport = HttpClientStreamableHttpTransport.builder(base).endpoint(url.getPath()).connectTimeout(TIMEOUT)
                .requestBuilder(HttpRequest.newBuilder().header("Authorization", "Bearer " + token)).build();
        try (var client = McpClient.sync(transport).build()) {
            client.initialize();
            var out = new ArrayList<ToolInfo>();
            var seen = new HashSet<String>();
            String cursor = null;
            int pages = 0;
            do {
                var page = client.listTools(cursor);
                page.tools().forEach(t -> out.add(new ToolInfo(t.name(), t.description(),
                        t.annotations() != null && Boolean.TRUE.equals(t.annotations().readOnlyHint()))));
                cursor = page.nextCursor();
            } while (cursor != null && seen.add(cursor) && ++pages < MAX_PAGES);
            return out;
        }
    }
}
