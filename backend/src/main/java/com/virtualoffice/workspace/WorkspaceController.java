package com.virtualoffice.workspace;

import com.virtualoffice.auth.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class WorkspaceController {
    record WorkspaceIn(@NotBlank @Size(max = 100) String name) { }

    record BudgetIn(@NotNull @DecimalMin("0") @DecimalMax("99999999.99") BigDecimal monthlyBudgetUsd) { }

    record DigestIn(@NotNull @Min(0) @Max(23) Integer hour, @NotBlank @Size(max = 64) String timeZone) { }

    private final Workspaces workspaces;

    WorkspaceController(Workspaces workspaces) {
        this.workspaces = workspaces;
    }

    @GetMapping("/api/workspaces")
    List<Workspaces.Workspace> list(@AuthenticationPrincipal Jwt jwt) {
        return workspaces.listFor(UUID.fromString(jwt.getSubject()));
    }

    @PostMapping("/api/workspaces")
    @ResponseStatus(HttpStatus.CREATED)
    Workspaces.Workspace create(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody WorkspaceIn in) {
        return workspaces.create(UUID.fromString(jwt.getSubject()), in.name().strip());
    }

    @PatchMapping("/api/workspaces/{id}")
    Map<String, BigDecimal> update(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @Valid @RequestBody BudgetIn in) {
        requireOwner(jwt, id);
        var budget = in.monthlyBudgetUsd().setScale(2, RoundingMode.HALF_UP);
        workspaces.setBudget(id, budget);
        return Map.of("monthlyBudgetUsd", budget);
    }

    @GetMapping("/api/workspaces/{id}/digest")
    Workspaces.Digest digest(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        requireOwner(jwt, id);
        return workspaces.digest(id);
    }

    @PutMapping("/api/workspaces/{id}/digest")
    Workspaces.Digest setDigest(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @Valid @RequestBody DigestIn in) {
        requireOwner(jwt, id);
        String zone = in.timeZone().strip();
        // Chỉ tên vùng IANA: ZoneId.of còn nhận "+07:00" mà Postgres hiểu theo POSIX (ngược dấu).
        if (!ZoneId.getAvailableZoneIds().contains(zone) || !workspaces.knownTimeZone(zone))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "timeZone: múi giờ không hợp lệ " + zone);
        var d = new Workspaces.Digest(in.hour(), zone);
        workspaces.setDigest(id, d);
        return d;
    }

    private void requireOwner(Jwt jwt, UUID id) {
        var w = workspaces.select(UUID.fromString(jwt.getSubject()), id.toString()).orElseThrow(Permissions::denied);
        if (!w.role().equals("owner")) throw Permissions.denied();
    }
}
