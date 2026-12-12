package com.virtualoffice.usage;

import com.virtualoffice.auth.CurrentUser;
import com.virtualoffice.workspace.Workspaces;
import java.time.Clock;
import java.time.YearMonth;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class UsageController {
    private final Usage usage;
    private final Workspaces workspaces;

    UsageController(Usage usage, Workspaces workspaces) {
        this.usage = usage;
        this.workspaces = workspaces;
    }

    @GetMapping("/api/usage")
    Usage.UsageReport report(@AuthenticationPrincipal Jwt jwt, @RequestParam(required = false) YearMonth month) {
        return usage.report(CurrentUser.from(jwt, workspaces).workspaceId(), month == null ? YearMonth.now(Clock.systemUTC()) : month);
    }
}
