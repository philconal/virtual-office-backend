package com.virtualoffice.agent;

import com.virtualoffice.auth.CurrentUser;
import com.virtualoffice.workspace.Workspaces;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AgentToolsController {
    private final Agents agents;
    private final Workspaces workspaces;

    AgentToolsController(Agents agents, Workspaces workspaces) {
        this.agents = agents;
        this.workspaces = workspaces;
    }

    @PutMapping("/api/agents/{id}/tools")
    Agents.ToolsView put(@AuthenticationPrincipal Jwt jwt, @PathVariable String id, @RequestBody List<Agents.ToolConfig> tools) {
        return agents.setTools(CurrentUser.from(jwt, workspaces).workspaceId(), id, tools);
    }
}
