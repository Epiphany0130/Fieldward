package com.fieldward.realtime;

import com.fieldward.account.AccountPrincipal;
import com.fieldward.credits.CreditService;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile({"local-diagnosis", "local-interview", "local-learning"})
class LocalCallCreditController {
    enum Stage { DIAGNOSIS, INTERVIEW, LEARNING }

    private final CreditService credits;

    LocalCallCreditController(CreditService credits) { this.credits = credits; }

    @GetMapping("/api/realtime/call-credits")
    CreditService.CallAvailability availability(@AuthenticationPrincipal AccountPrincipal principal,
            @RequestParam String accountId, @RequestParam Stage stage) {
        if (!Long.toString(principal.accountId()).equals(accountId))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return credits.callAvailability(principal.accountId(), stage == Stage.LEARNING ? "FREE" : stage.name());
    }
}
