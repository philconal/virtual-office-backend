package com.virtualoffice.agent;

import com.virtualoffice.auth.CurrentUser;
import com.virtualoffice.workspace.Workspaces;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AgentController {
    private final Agents agents;
    private final Workspaces workspaces;

    AgentController(Agents agents, Workspaces workspaces) {
        this.agents = agents;
        this.workspaces = workspaces;
    }

    @GetMapping("/api/agents")
    List<Agents.AgentView> list(@AuthenticationPrincipal Jwt jwt) {
        return agents.list(CurrentUser.from(jwt, workspaces).workspaceId());
    }
}
