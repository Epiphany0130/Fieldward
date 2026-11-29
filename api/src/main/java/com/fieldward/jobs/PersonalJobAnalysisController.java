package com.fieldward.jobs;

import com.fieldward.account.AccountPrincipal;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/jobs/personal-analysis")
class PersonalJobAnalysisController {
    private final PersonalJobAnalysisService service;
    private final long points; private final int dailyLimit; private final boolean enabled;
    PersonalJobAnalysisController(PersonalJobAnalysisService service, @Value("${fieldward.credits.ai-points:1}") long points,
            @Value("${fieldward.jobs.personal-analysis-daily-limit:10}") int dailyLimit,
            @Value("${fieldward.jobs.personal-analysis-enabled:true}") boolean enabled) { this.service=service; this.points=points; this.dailyLimit=dailyLimit; this.enabled=enabled; }
    @GetMapping("/options") Options options() { return new Options(points,enabled ? dailyLimit : 0); }
    @GetMapping("/evidence/{id}") PersonalJobAnalysisService.Evidence evidence(@AuthenticationPrincipal AccountPrincipal principal, @PathVariable long id) {
        return service.evidence(principal.accountId(),id);
    }
    @PostMapping("/{version}") PersonalJobAnalysis.Result analyze(@AuthenticationPrincipal AccountPrincipal principal, @PathVariable long version) {
        return service.analyze(principal.accountId(),version);
    }
    record Options(long pointsPerAnalysis,int dailyLimit) {}
}
