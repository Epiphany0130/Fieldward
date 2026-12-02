package com.fieldward.mentor;

import com.fieldward.account.AccountPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/career/direction-changes")
class DirectionChangeController {
    private final DirectionChangeService changes;
    DirectionChangeController(DirectionChangeService changes) { this.changes = changes; }
    record Request(@NotBlank @jakarta.validation.constraints.Pattern(regexp = "[0-9]{1,19}") String accountId, @NotBlank String directionId) {}
    @PostMapping
    DirectionChangeService.Proposal propose(@AuthenticationPrincipal AccountPrincipal account, @Valid @RequestBody Request request) {
        CareerController.requireOwner(account, request.accountId());
        return changes.propose(account.accountId(), request.directionId());
    }
    @PostMapping("/{id}/cancel")
    void cancel(@AuthenticationPrincipal AccountPrincipal account, @PathVariable UUID id, @Valid @RequestBody CareerController.AccountInput input) {
        CareerController.requireOwner(account,input.accountId());
        changes.cancel(account.accountId(),id);
    }
    @PostMapping("/{id}/confirm")
    DirectionChangeService.DirectionView confirm(@AuthenticationPrincipal AccountPrincipal account, @PathVariable UUID id, @Valid @RequestBody CareerController.AccountInput input) {
        CareerController.requireOwner(account, input.accountId());
        return changes.confirmDirectionChange(account.accountId(), id);
    }
}
