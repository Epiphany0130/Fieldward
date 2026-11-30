package com.fieldward.mentor;

import com.fieldward.account.AccountPrincipal;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/mentor/diagnosis-reports")
class DiagnosisReportController {
    private final DiagnosisReports reports;
    DiagnosisReportController(DiagnosisReports reports) { this.reports = reports; }

    @GetMapping java.util.List<DiagnosisReports.Report> list(@AuthenticationPrincipal AccountPrincipal account) { return reports.list(account.accountId()); }
    @GetMapping("/{session}")
    DiagnosisReports.Report get(@AuthenticationPrincipal AccountPrincipal account, @PathVariable UUID session) {
        return reports.get(account.accountId(), session);
    }
}
