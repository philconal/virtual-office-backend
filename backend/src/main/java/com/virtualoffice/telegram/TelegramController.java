package com.virtualoffice.telegram;

import com.virtualoffice.auth.CurrentUser;
import com.virtualoffice.workspace.Permissions;
import com.virtualoffice.workspace.Workspaces;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Liên kết Telegram của chính owner đang đăng nhập (FR-9.2); chỉ owner thao tác qua Telegram nên chỉ owner liên kết. */
@RestController
class TelegramController {
    private final Telegram telegram;
    private final Workspaces workspaces;
    private final Permissions permissions;

    TelegramController(Telegram telegram, Workspaces workspaces, Permissions permissions) {
        this.telegram = telegram;
        this.workspaces = workspaces;
        this.permissions = permissions;
    }

    private CurrentUser owner(Jwt jwt) {
        var cu = CurrentUser.from(jwt, workspaces);
        permissions.requireOwner(cu);
        return cu;
    }

    @PostMapping("/api/telegram/link-code")
    @ResponseStatus(HttpStatus.CREATED)
    Telegram.LinkCode linkCode(@AuthenticationPrincipal Jwt jwt) {
        var cu = owner(jwt);
        return telegram.issueLinkCode(cu.workspaceId(), cu.userId());
    }

    @GetMapping("/api/telegram/link")
    Telegram.LinkStatus link(@AuthenticationPrincipal Jwt jwt) {
        var cu = owner(jwt);
        return telegram.linkStatus(cu.workspaceId(), cu.userId());
    }

    @DeleteMapping("/api/telegram/link")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void unlink(@AuthenticationPrincipal Jwt jwt) {
        var cu = owner(jwt);
        telegram.unlink(cu.workspaceId(), cu.userId());
    }
}
