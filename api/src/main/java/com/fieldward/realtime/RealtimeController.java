package com.fieldward.realtime;

import com.fieldward.account.AccountPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/realtime")
class RealtimeController {
    private final RealtimeSessionService sessions;
    private final RealtimeAuthorization authorization;
    private final boolean enabled;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LocalDiagnosisExperiment localDiagnosis;
    private final com.fieldward.mentor.DiagnosisSessions diagnosis;
    private final com.fieldward.mentor.InterviewSessions interviews;
    private DiagnosisIntent intents;
    @org.springframework.beans.factory.annotation.Autowired
    void setIntents(DiagnosisIntent intents) { this.intents=intents; }
    @org.springframework.beans.factory.annotation.Autowired
    RealtimeController(RealtimeSessionService sessions, RealtimeAuthorization authorization, com.fieldward.mentor.DiagnosisSessions diagnosis, com.fieldward.mentor.InterviewSessions interviews) {
        this(sessions, authorization, diagnosis, interviews, false);
    }
    RealtimeController(RealtimeSessionService sessions, RealtimeAuthorization authorization) { this(sessions, authorization, null, null, false); }
    RealtimeController(RealtimeSessionService sessions, RealtimeAuthorization authorization, com.fieldward.mentor.DiagnosisSessions diagnosis, boolean enabled) {
        this(sessions,authorization,diagnosis,null,enabled);
    }
    RealtimeController(RealtimeSessionService sessions, RealtimeAuthorization authorization, com.fieldward.mentor.DiagnosisSessions diagnosis, com.fieldward.mentor.InterviewSessions interviews, boolean enabled) {
        this.sessions = sessions; this.authorization = authorization; this.diagnosis = diagnosis; this.interviews = interviews; this.enabled = enabled;
    }
    private void requireEnabled() {
        if (!enabled) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "实时对话尚未开放");
        authorization.requireConfigured();
    }
    private void requireDiagnosisEnabled() {
        if (localDiagnosis == null) requireEnabled();
        else authorization.requireConfigured();
    }
    record Start(@NotBlank String purpose, @NotBlank String mode, @NotBlank @Size(max=150) String requestId, @Size(max=150) String directionId, Long resumeVersion, Long jobVersion, String accountId) {
        Start(String purpose,String mode,String requestId,String directionId) { this(purpose,mode,requestId,directionId,null,null,null); }
    }
    enum ProgressStage {
        ANSWER_RECEIVED("已收到本轮回答"), FOLLOW_UP_PENDING("等待下一轮追问");
        final String label;
        ProgressStage(String label) { this.label = label; }
    }
    record Checkpoint(@PositiveOrZero int revision, @NotNull ProgressStage stage) {}
    record Finish(@NotBlank @Size(max=150) String requestId) {}
    record Grant(String token) {}
    record AccountBinding(@NotBlank String accountId) {}
    record IntentStart(@NotBlank String accountId, @NotBlank @Size(max=150) String directionId, @NotBlank String mode) {}
    record IntentId(UUID id) {}
    @PostMapping("/diagnosis-intents")
    IntentId issueIntent(@AuthenticationPrincipal AccountPrincipal account, @Valid @RequestBody AccountBinding input) {
        requireDiagnosisEnabled();
        if (!Long.toString(account.accountId()).equals(input.accountId())) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN);
        return new IntentId(intents.issue(account.accountId()));
    }
    @PostMapping("/diagnosis-intents/{id}/start")
    RealtimeSessionService.SessionView startIntent(@AuthenticationPrincipal AccountPrincipal account, @PathVariable UUID id, @Valid @RequestBody IntentStart input) {
        requireDiagnosisEnabled();
        if (!Long.toString(account.accountId()).equals(input.accountId())) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN);
        if (localDiagnosis != null && !"PHONE".equals(input.mode()) && !"VIDEO".equals(input.mode()))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST);
        return intents.start(account.accountId(),id,input.directionId(),input.mode());
    }
    @PostMapping("/diagnosis-intents/{id}/cancel")
    void cancelIntent(@AuthenticationPrincipal AccountPrincipal account, @PathVariable UUID id, @Valid @RequestBody AccountBinding input) {
        requireDiagnosisEnabled();
        if (!Long.toString(account.accountId()).equals(input.accountId())) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN);
        intents.cancel(account.accountId(),id);
    }
    @PostMapping
    RealtimeSessionService.SessionView start(@AuthenticationPrincipal AccountPrincipal account, @Valid @RequestBody Start input) {
        requireEnabled();
        if (!Long.toString(account.accountId()).equals(input.accountId())) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN, "当前登录账号已变更");
        if ("DIAGNOSIS".equals(input.purpose())) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "请先创建诊断意图");
        }
        if ("INTERVIEW".equals(input.purpose())) {
            if (input.resumeVersion()==null) throw new IllegalArgumentException("missing resume version");
            return interviews.start(account.accountId(),input.mode(),input.requestId(),input.resumeVersion(),input.jobVersion(),input.directionId());
        }
        return sessions.start(account.accountId(), input.purpose(), input.mode(), input.requestId());
    }
    @GetMapping("/diagnosis-by-request")
    RealtimeSessionService.SessionView findDiagnosisStart(@AuthenticationPrincipal AccountPrincipal account, @RequestParam String accountId, @RequestParam String requestId) {
        requireEnabled();
        if (!Long.toString(account.accountId()).equals(accountId)) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN, "当前登录账号已变更");
        return sessions.findDiagnosisStart(account.accountId(), requestId);
    }
    @GetMapping("/{id}")
    RealtimeSessionService.SessionView get(@AuthenticationPrincipal AccountPrincipal account, @PathVariable UUID id) { return sessions.get(account.accountId(), id); }
    @PostMapping("/{id}/checkpoint")
    RealtimeSessionService.SessionView checkpoint(@AuthenticationPrincipal AccountPrincipal account, @PathVariable UUID id, @Valid @RequestBody Checkpoint input) { requireEnabled(); return sessions.checkpoint(account.accountId(), id, input.revision(), input.stage().label); }
    @PostMapping("/{id}/resume")
    RealtimeSessionService.SessionView resume(@AuthenticationPrincipal AccountPrincipal account, @PathVariable UUID id) { requireEnabled(); return sessions.resume(account.accountId(), id); }
    @PostMapping("/{id}/finish")
    RealtimeSessionService.SessionView finish(@AuthenticationPrincipal AccountPrincipal account, @PathVariable UUID id, @Valid @RequestBody Finish input) { requireEnabled(); return sessions.finish(account.accountId(), id, input.requestId()); }
    @PostMapping("/{id}/grant")
    Grant grant(@AuthenticationPrincipal AccountPrincipal account, @PathVariable UUID id) {
        requireDiagnosisEnabled();
        var session = sessions.get(account.accountId(), id);
        if (!session.status().equals("ACTIVE")) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "会话未进行");
        if (localDiagnosis != null) localDiagnosis.requireLocal(account.accountId(), id);
        return new Grant(authorization.issue(account.accountId(), id));
    }
    @PostMapping("/{id}/abort-before-provider")
    RealtimeSessionService.SessionView abortBeforeProvider(@AuthenticationPrincipal AccountPrincipal account, @PathVariable UUID id, @Valid @RequestBody AccountBinding input) {
        requireEnabled();
        if (!Long.toString(account.accountId()).equals(input.accountId())) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN, "当前登录账号已变更");
        return sessions.abortBeforeProvider(account.accountId(), id);
    }
}
