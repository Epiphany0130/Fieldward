package com.fieldward.realtime;

import com.fieldward.account.AccountPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile("local-diagnosis")
class LocalDiagnosisProgressController {
    private final LocalDiagnosisProgress progress;
    private final LocalDiagnosisExperiment experiment;
    private final RealtimeAuthorization auth;
    private final DiagnosisIntent intents;
    LocalDiagnosisProgressController(LocalDiagnosisProgress progress, LocalDiagnosisExperiment experiment,
                                     RealtimeAuthorization auth, DiagnosisIntent intents) {
        this.progress=progress; this.experiment=experiment; this.auth=auth; this.intents=intents;
    }
    record Available(String accountId, LocalDiagnosisProgress.Progress progress) {}
    @GetMapping("/api/realtime/local-diagnosis/progress")
    Available latest(@AuthenticationPrincipal AccountPrincipal student, @RequestParam String directionId,
                     @RequestParam(required=false) String mode) {
        return new Available(Long.toString(student.accountId()),progress.latest(student.accountId(),directionId,mode));
    }
    record Resume(@NotBlank String accountId,@NotBlank String directionId,@NotBlank String mode,@NotNull UUID sessionId) {}
    @PostMapping("/api/realtime/diagnosis-intents/{intent}/resume")
    RealtimeSessionService.SessionView resume(@AuthenticationPrincipal AccountPrincipal student,
            @PathVariable UUID intent, @Valid @RequestBody Resume request) {
        if (!Long.toString(student.accountId()).equals(request.accountId()) || !java.util.Set.of("PHONE","VIDEO").contains(request.mode()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return intents.resume(student.accountId(),intent,request.directionId(),request.mode(),request.sessionId());
    }
    private void authorize(String credential, String grant, long owner, UUID session) {
        if (!auth.serviceCredential(credential) || grant==null || !auth.verify(grant,owner,session))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        experiment.requireLocal(owner,session);
    }
    @GetMapping("/api/internal/realtime/local-diagnosis-progress/{session}")
    LocalDiagnosisProgress.Progress restore(@RequestHeader(value="X-Realtime-Service",required=false) String credential,
            @RequestHeader(value="X-Realtime-Grant",required=false) String grant,@PathVariable UUID session,
            @RequestParam long accountId,@RequestParam UUID operationId,@RequestParam long epoch) {
        authorize(credential,grant,accountId,session);
        return progress.restore(accountId,session,operationId,epoch);
    }
    record Turn(@Positive long accountId,@NotNull UUID sessionId,@NotNull UUID operationId,
                @NotNull @PositiveOrZero Long epoch,@Positive int revision) {}
    @PostMapping("/api/internal/realtime/local-diagnosis-answer")
    LocalDiagnosisProgress.Progress answer(@RequestHeader(value="X-Realtime-Service",required=false) String credential,
            @RequestHeader(value="X-Realtime-Grant",required=false) String grant,@Valid @RequestBody Turn turn) {
        authorize(credential,grant,turn.accountId(),turn.sessionId());
        return progress.answer(turn.accountId(),turn.sessionId(),turn.operationId(),turn.epoch(),turn.revision());
    }
}
