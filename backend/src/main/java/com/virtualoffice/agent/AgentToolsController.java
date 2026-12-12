package com.virtualoffice.agent;

import com.virtualoffice.auth.CurrentUser;
import com.virtualoffice.workspace.Permissions;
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
    private final Permissions permissions;

    AgentToolsController(Agents agents, Workspaces workspaces, Permissions permissions) {
        this.agents = agents;
        this.workspaces = workspaces;
        this.permissions = permissions;
    }

    @PutMapping("/api/agents/{id}/tools")
    Agents.ToolsView put(@AuthenticationPrincipal Jwt jwt, @PathVariable String id, @RequestBody List<Agents.ToolConfig> tools) {
        var cu = CurrentUser.from(jwt, workspaces);
        permissions.require(cu, Permissions.Action.MANAGE_AGENTS);
        return agents.setTools(cu.workspaceId(), id, tools);
    }
}
