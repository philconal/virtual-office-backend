package com.virtualoffice.execution;

import com.virtualoffice.auth.CurrentUser;
import com.virtualoffice.workspace.Permissions;
import com.virtualoffice.workspace.Workspaces;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class ApprovalController {
    record DecisionIn(@NotBlank String decision, String reason) { }

    private final Approvals approvals;
    private final Workspaces workspaces;
    private final Permissions permissions;

    ApprovalController(Approvals approvals, Workspaces workspaces, Permissions permissions) {
        this.approvals = approvals;
        this.workspaces = workspaces;
        this.permissions = permissions;
    }

    @GetMapping("/api/approvals")
    List<Approvals.ApprovalView> pending(@AuthenticationPrincipal Jwt jwt, @RequestParam(defaultValue = "pending") String status) {
        if (!status.equals("pending")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "status chỉ hỗ trợ pending");
        return approvals.pending(CurrentUser.from(jwt, workspaces).workspaceId());
    }

    @PostMapping("/api/approvals/{id}")
    Map<String, String> decide(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @Valid @RequestBody DecisionIn in) {
        var cu = CurrentUser.from(jwt, workspaces);
        if (!permissions.canDecide(cu, id)) throw Permissions.denied();
        approvals.decide(cu.workspaceId(), cu.userId(), id, in.decision(), in.reason());
        return Map.of("approvalId", id.toString(), "decision", in.decision());
    }
}
