package com.virtualoffice.requirement;

import com.virtualoffice.auth.CurrentUser;
import com.virtualoffice.workspace.Permissions;
import com.virtualoffice.workspace.Workspaces;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Owner và member đều giao và xem yêu cầu; huỷ là owner hoặc chính người tạo (thiết kế mục 9, FR-3.1, FR-3.3). */
@RestController
class RequirementController {
    record RequirementIn(@NotNull UUID teamId, @NotBlank @Size(max = 200) String title, @NotBlank @Size(max = 20000) String body) {
        RequirementIn {
            title = title == null ? null : title.strip();
            body = body == null ? null : body.strip();
        }
    }

    private final Requirements requirements;
    private final RequirementEngine engine;
    private final Tracker tracker;
    private final Workspaces workspaces;
    private final Permissions permissions;

    RequirementController(Requirements requirements, RequirementEngine engine, Tracker tracker, Workspaces workspaces, Permissions permissions) {
        this.requirements = requirements;
        this.engine = engine;
        this.tracker = tracker;
        this.workspaces = workspaces;
        this.permissions = permissions;
    }

    @PostMapping("/api/requirements")
    @ResponseStatus(HttpStatus.CREATED)
    Requirements.Requirement create(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody RequirementIn in) {
        var cu = CurrentUser.from(jwt, workspaces);
        return requirements.create(cu.workspaceId(), cu.userId(), in.teamId(), in.title(), in.body());
    }

    @GetMapping("/api/requirements")
    List<Requirements.Requirement> list(@AuthenticationPrincipal Jwt jwt) {
        return requirements.list(CurrentUser.from(jwt, workspaces).workspaceId());
    }

    @GetMapping("/api/requirements/{id}")
    Requirements.Requirement get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return requirements.get(CurrentUser.from(jwt, workspaces).workspaceId(), id);
    }

    record MessageIn(@NotBlank @Size(max = 4000) String text) {
        MessageIn {
            text = text == null ? null : text.strip();
        }
    }

    @GetMapping("/api/requirements/{id}/alerts")
    List<Tracker.Alert> alerts(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        requirements.get(CurrentUser.from(jwt, workspaces).workspaceId(), id);
        return tracker.alerts(id);
    }

    @GetMapping("/api/requirements/{id}/parts")
    List<Requirements.Part> parts(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return requirements.parts(CurrentUser.from(jwt, workspaces).workspaceId(), id);
    }

    @GetMapping("/api/requirements/{id}/messages")
    List<Requirements.Message> messages(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return requirements.messages(CurrentUser.from(jwt, workspaces).workspaceId(), id);
    }

    /** Owner trả lời câu hỏi làm rõ trên web (FR-4.3); member chỉ xem. */
    @PostMapping("/api/requirements/{id}/messages")
    @ResponseStatus(HttpStatus.CREATED)
    List<Requirements.Message> answer(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @Valid @RequestBody MessageIn in) {
        var cu = CurrentUser.from(jwt, workspaces);
        permissions.requireOwner(cu);
        switch (engine.answer(cu.workspaceId(), id, cu.userId(), in.text(), "web", null, null)) {
            case NOT_FOUND -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no requirement " + id);
            case NOT_WAITING -> throw new ResponseStatusException(HttpStatus.CONFLICT, "Yêu cầu không chờ câu trả lời");
            case OK -> { }
        }
        return requirements.messages(cu.workspaceId(), id);
    }

    record DecisionIn(@NotNull RequirementEngine.Decision decision, @Size(max = 4000) String text) {
        DecisionIn {
            text = text == null ? null : text.strip();
        }
    }

    /** Owner duyệt/từ chối/góp ý plan trên web (FR-6.3), hoặc chọn cách làm tiếp khi plan bị từ chối quá số lần (FR-6.5). */
    record PersonDecisionIn(@NotNull RequirementEngine.PersonDecision decision, String agent) { }

    /** Owner trả lời "người thật vắng" trên web (FR-11.9). */
    @PostMapping("/api/requirements/{id}/person/decision")
    Requirements.Requirement decidePerson(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @Valid @RequestBody PersonDecisionIn in) {
        var cu = CurrentUser.from(jwt, workspaces);
        permissions.requireOwner(cu);
        switch (engine.decidePerson(cu.workspaceId(), id, cu.userId(), in.decision(), in.agent(), "web")) {
            case NOT_FOUND -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no requirement " + id);
            case NOT_WAITING -> throw new ResponseStatusException(HttpStatus.CONFLICT, "Yêu cầu không chờ quyết định về người thật (đã có người quyết định?)");
            case INVALID -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "agent: người thay phải là agent khác trong nhóm, đại diện một người đã đồng ý");
            case OK -> { }
        }
        return requirements.get(cu.workspaceId(), id);
    }

    @PostMapping("/api/requirements/{id}/plan/decision")
    Requirements.Requirement decide(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @Valid @RequestBody DecisionIn in) {
        var cu = CurrentUser.from(jwt, workspaces);
        permissions.requireOwner(cu);
        if ((in.decision() == RequirementEngine.Decision.COMMENT || in.decision() == RequirementEngine.Decision.REVISE)
                && (in.text() == null || in.text().isEmpty()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "text: cần nội dung góp ý");
        switch (engine.decide(cu.workspaceId(), id, cu.userId(), in.decision(), in.text(), "web", null)) {
            case NOT_FOUND -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no requirement " + id);
            case NOT_WAITING -> throw new ResponseStatusException(HttpStatus.CONFLICT, "Plan không chờ quyết định này (đã có người quyết định?)");
            case OK -> { }
        }
        return requirements.get(cu.workspaceId(), id);
    }

    @PostMapping("/api/requirements/{id}/cancel")
    Requirements.Requirement cancel(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        var cu = CurrentUser.from(jwt, workspaces);
        permissions.requireOwnerOrCreator(cu, requirements.get(cu.workspaceId(), id).createdBy());
        engine.cancel(cu.workspaceId(), id, cu.userId());
        return requirements.get(cu.workspaceId(), id);
    }
}
