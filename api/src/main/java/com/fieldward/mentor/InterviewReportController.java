package com.fieldward.mentor;

import com.fieldward.account.AccountPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/interview-reports")
class InterviewReportController {
    private final InterviewReports reports;
    InterviewReportController(InterviewReports reports) { this.reports=reports; }
    @GetMapping List<InterviewReports.Report> list(@AuthenticationPrincipal AccountPrincipal account) { return reports.list(account.accountId()); }
    @GetMapping("/{session}") InterviewReports.Report get(@AuthenticationPrincipal AccountPrincipal account, @PathVariable UUID session) { return reports.get(account.accountId(),session); }
    @PostMapping("/{session}/topics/{index}/chat") MentorTurnMapper.Side chat(@AuthenticationPrincipal AccountPrincipal account, @PathVariable UUID session, @PathVariable int index, @Valid @RequestBody Input input) {
        if (!Long.toString(account.accountId()).equals(input.accountId())) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"当前登录账号已变更，请重新登录后继续");
        return reports.openTopic(account.accountId(),session,index);
    }
    record Input(@NotBlank @Pattern(regexp="[0-9]{1,19}") String accountId) {}
}
