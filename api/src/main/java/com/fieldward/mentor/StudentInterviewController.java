package com.fieldward.mentor;

import com.fieldward.account.AccountPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/realtime/student-interviews")
class StudentInterviewController {
    private final StudentInterviews interviews;
    StudentInterviewController(StudentInterviews interviews) { this.interviews=interviews; }

    record Start(@AssertTrue boolean consent, @NotBlank String accountId, @NotNull UUID requestId, @Positive long resumeVersion,
                 @Positive Long jobVersion, @Size(max=150) String directionId, @NotNull @Pattern(regexp="PHONE|VIDEO") String mode) {}
    record Turn(@NotBlank String accountId, @NotNull @Min(0) @Max(2) Integer ordinal, @NotNull @Size(max=320) String points, @Size(max=120) String presentation) {}
    record Retry(@NotBlank String accountId, @NotNull @Min(0) @Max(2) Integer ordinal,
                 @NotNull @Min(0) Integer revision, @Size(max=120) String presentation) {}
    record Owner(@NotBlank String accountId) {}
    private long owner(AccountPrincipal principal,String id) {
        if (!Long.toString(principal.accountId()).equals(id))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"当前登录账号已变更。");
        return principal.accountId();
    }
    @PostMapping StudentInterviews.Open start(@AuthenticationPrincipal AccountPrincipal principal,@Valid @RequestBody Start input) {
        return interviews.start(owner(principal,input.accountId()),input);
    }
    @GetMapping("/active") StudentInterviews.Open active(@AuthenticationPrincipal AccountPrincipal principal,@RequestParam String accountId) {
        return interviews.active(owner(principal,accountId));
    }
    @PostMapping("/{id}/turn") StudentInterviews.Reply turn(@AuthenticationPrincipal AccountPrincipal principal,@PathVariable UUID id,@Valid @RequestBody Turn input) {
        return interviews.turn(owner(principal,input.accountId()),id,input.ordinal(),MentorResumes.redactContacts(input.points().strip()),input.presentation());
    }
    @PostMapping("/{id}/retry") StudentInterviews.Reply retry(@AuthenticationPrincipal AccountPrincipal principal,@PathVariable UUID id,@Valid @RequestBody Retry input) {
        return interviews.retry(owner(principal,input.accountId()),id,input.ordinal(),input.revision(),input.presentation());
    }
    @PostMapping("/{id}/cancel") StudentInterviews.Closed cancel(@AuthenticationPrincipal AccountPrincipal principal,@PathVariable UUID id,@Valid @RequestBody Owner input) {
        return interviews.cancel(owner(principal,input.accountId()),id);
    }
}
