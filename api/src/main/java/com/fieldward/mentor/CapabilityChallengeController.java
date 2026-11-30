package com.fieldward.mentor;

import com.fieldward.account.AccountPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/mentor/challenges")
class CapabilityChallengeController {
    private final CapabilityChallenges challenges;
    private final ChallengeReassessment reassessments;
    CapabilityChallengeController(CapabilityChallenges challenges, ChallengeReassessment reassessments) { this.challenges=challenges; this.reassessments=reassessments; }
    @GetMapping List<CapabilityChallenges.Challenge> list(@AuthenticationPrincipal AccountPrincipal account) { return challenges.list(account.accountId()); }
    @PostMapping CapabilityChallenges.Challenge create(@AuthenticationPrincipal AccountPrincipal account,@Valid @RequestBody Create input) {
        check(account,input.accountId()); return challenges.create(account.accountId(),input.requestId(),input.evidenceId(),input.explanation());
    }
    @PostMapping("/job-requirements") CapabilityChallenges.Challenge createJob(@AuthenticationPrincipal AccountPrincipal account,@Valid @RequestBody JobCreate input) {
        check(account,input.accountId()); return challenges.createJob(account.accountId(),input.requestId(),input.jobVersion(),input.title(),input.sourceText(),input.capabilityId(),input.explanation());
    }
    @PostMapping("/reports") CapabilityChallenges.Challenge createReport(@AuthenticationPrincipal AccountPrincipal account,@Valid @RequestBody ReportCreate input) {
        check(account,input.accountId()); return challenges.createReport(account.accountId(),input.requestId(),input.assessmentId(),input.excerpt(),input.explanation());
    }
    @PostMapping("/diagnosis-reports") CapabilityChallenges.Challenge createDiagnosis(@AuthenticationPrincipal AccountPrincipal account,@Valid @RequestBody DiagnosisCreate input) {
        check(account,input.accountId()); return challenges.createDiagnosis(account.accountId(),input.requestId(),input.sessionId(),input.excerpt(),input.explanation());
    }
    @GetMapping("/capabilities") List<CapabilityChallenges.CatalogItem> catalog() { return challenges.catalog(); }
    @PostMapping("/{id}/capability") CapabilityChallenges.Challenge selectCapability(@AuthenticationPrincipal AccountPrincipal account,@PathVariable @Positive long id,@Valid @RequestBody SelectCapability input) {
        check(account,input.accountId()); return challenges.selectCapability(account.accountId(),id,input.capabilityId());
    }
    @PostMapping("/{id}/resolve") CapabilityChallenges.Challenge resolve(@AuthenticationPrincipal AccountPrincipal account,@PathVariable @Positive long id,@Valid @RequestBody Resolve input) {
        check(account,input.accountId()); return challenges.resolve(account.accountId(),id,input.evidenceId());
    }
    @PostMapping("/{id}/followup") CapabilityChallenges.Challenge followup(@AuthenticationPrincipal AccountPrincipal account,@PathVariable @Positive long id,@Valid @RequestBody Followup input) {
        check(account,input.accountId()); return challenges.followup(account.accountId(),id,input.requestId());
    }
    record Followup(@NotBlank String accountId,@NotBlank @Size(max=128) String requestId) {}
    @GetMapping("/{id}/reassessment") ChallengeReassessment.Revision reassessment(@AuthenticationPrincipal AccountPrincipal account,@PathVariable @Positive long id) {
        challenges.get(account.accountId(),id); return reassessments.get(account.accountId(),id);
    }
    @PostMapping("/{id}/reassessment") ChallengeReassessment.Revision reassess(@AuthenticationPrincipal AccountPrincipal account,@PathVariable @Positive long id,@Valid @RequestBody Reassess input) {
        check(account,input.accountId()); return reassessments.revise(account.accountId(),id);
    }
    record Reassess(@NotBlank String accountId) {}
    private void check(AccountPrincipal account,String expected) { if (!Long.toString(account.accountId()).equals(expected)) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"当前登录账号已变更"); }
    record Create(@NotBlank String accountId,@NotBlank @Size(max=128) String requestId,@Positive long evidenceId,@NotBlank @Size(max=4000) String explanation) {}
    record JobCreate(@NotBlank String accountId,@NotBlank @Size(max=128) String requestId,@Positive long jobVersion,@NotBlank @Size(max=200) String title,@NotBlank @Size(max=1000) String sourceText,@Size(max=200) String capabilityId,@NotBlank @Size(max=4000) String explanation) {}
    record ReportCreate(@NotBlank String accountId,@NotBlank @Size(max=128) String requestId,@Positive long assessmentId,@NotBlank @Size(max=1000) String excerpt,@NotBlank @Size(max=4000) String explanation) {}
    record DiagnosisCreate(@NotBlank String accountId,@NotBlank @Size(max=128) String requestId,@jakarta.validation.constraints.NotNull java.util.UUID sessionId,@NotBlank @Size(max=1000) String excerpt,@NotBlank @Size(max=4000) String explanation) {}
    record SelectCapability(@NotBlank String accountId,@NotBlank @Size(max=200) String capabilityId) {}
    record Resolve(@NotBlank String accountId,@Positive long evidenceId) {}
}
