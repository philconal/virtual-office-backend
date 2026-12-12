package com.virtualoffice.connection;

import java.util.List;

public interface GithubGateway {
    record ToolInfo(String name, String description, boolean readOnly) { }

    String login(String token);

    List<ToolInfo> tools(String token);
}
