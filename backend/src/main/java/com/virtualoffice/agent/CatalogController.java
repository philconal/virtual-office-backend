package com.virtualoffice.agent;

import com.virtualoffice.auth.CurrentUser;
import com.virtualoffice.workspace.Workspaces;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class CatalogController {
    private final ToolCatalog catalog;
    private final Workspaces workspaces;

    CatalogController(ToolCatalog catalog, Workspaces workspaces) {
        this.catalog = catalog;
        this.workspaces = workspaces;
    }

    @GetMapping("/api/tools")
    ToolCatalog.Catalog tools(@AuthenticationPrincipal Jwt jwt) {
        return catalog.of(CurrentUser.from(jwt, workspaces).workspaceId());
    }

    @GetMapping("/api/models")
    List<String> models() {
        return ToolCatalog.MODELS;
    }
}
