package com.fieldward.realtime;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/internal/realtime")
class RealtimeInternalController {
    private final RealtimeSessionService sessions;
    private final RealtimeAuthorization authorization;
    private final boolean enabled;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LocalDiagnosisExperiment localDiagnosis;
    private final RealtimeGrantRenewal renewal;
    private final com.fieldward.mentor.InterviewReports interviewReports;
    private final com.fieldward.mentor.InterviewSessions interviewSessions;
    private final com.fieldward.mentor.DiagnosisReports diagnosisReports;
    private final com.fieldward.mentor.DiagnosisAtomicCompletion atomicCompletion;
    @org.springframework.beans.factory.annotation.Autowired
    RealtimeInternalController(RealtimeSessionService sessions, RealtimeAuthorization authorization, com.fieldward.mentor.InterviewReports interviewReports, com.fieldward.mentor.DiagnosisReports diagnosisReports, RealtimeGrantRenewal renewal, com.fieldward.mentor.InterviewSessions interviewSessions, com.fieldward.mentor.DiagnosisAtomicCompletion atomicCompletion) { this(sessions, authorization, interviewReports, diagnosisReports, renewal, interviewSessions, atomicCompletion, false); }
    RealtimeInternalController(RealtimeSessionService sessions, RealtimeAuthorization authorization, com.fieldward.mentor.InterviewReports interviewReports, com.fieldward.mentor.DiagnosisReports diagnosisReports, boolean enabled) { this(sessions, authorization, interviewReports, diagnosisReports, null, enabled); }
    RealtimeInternalController(RealtimeSessionService sessions, RealtimeAuthorization authorization, com.fieldward.mentor.InterviewReports interviewReports, com.fieldward.mentor.DiagnosisReports diagnosisReports, RealtimeGrantRenewal renewal, boolean enabled) { this(sessions,authorization,interviewReports,diagnosisReports,renewal,null,enabled); }
    RealtimeInternalController(RealtimeSessionService sessions, RealtimeAuthorization authorization, com.fieldward.mentor.InterviewReports interviewReports, com.fieldward.mentor.DiagnosisReports diagnosisReports, RealtimeGrantRenewal renewal, com.fieldward.mentor.InterviewSessions interviewSessions, boolean enabled) { this(sessions, authorization, interviewReports, diagnosisReports, renewal, interviewSessions, null, enabled); }
    RealtimeInternalController(RealtimeSessionService sessions, RealtimeAuthorization authorization, com.fieldward.mentor.InterviewReports interviewReports, com.fieldward.mentor.DiagnosisReports diagnosisReports, RealtimeGrantRenewal renewal, com.fieldward.mentor.InterviewSessions interviewSessions, com.fieldward.mentor.DiagnosisAtomicCompletion atomicCompletion, boolean enabled) { this.sessions = sessions; this.authorization = authorization; this.interviewReports = interviewReports; this.diagnosisReports = diagnosisReports; this.renewal = renewal; this.interviewSessions=interviewSessions; this.atomicCompletion=atomicCompletion; this.enabled = enabled; }
    RealtimeInternalController(RealtimeSessionService sessions, RealtimeAuthorization authorization, com.fieldward.mentor.InterviewReports interviewReports, boolean enabled) { this(sessions, authorization, interviewReports, null, enabled); }
    RealtimeInternalController(RealtimeSessionService sessions, RealtimeAuthorization authorization) { this(sessions, authorization, null, null, false); }
    RealtimeInternalController(RealtimeSessionService sessions, RealtimeAuthorization authorization, boolean enabled) { this(sessions, authorization, null, null, enabled); }
    record Event(@Positive long accountId, @NotNull UUID sessionId, @NotBlank @Size(max=150) String eventId, @PositiveOrZero int segment) {}
    record Heartbeat(@Positive long accountId, @NotNull UUID sessionId) {}
    record ProviderStartResult(boolean started) {}
    @PostMapping("/provider-start")
    ProviderStartResult providerStart(@RequestHeader(value="X-Realtime-Service", required=false) String credential, @RequestHeader(value="X-Realtime-Grant", required=false) String grant, @Valid @RequestBody Heartbeat event) {
        authenticate(credential, grant, event.accountId(), event.sessionId());
        sessions.markProviderStarted(event.accountId(), event.sessionId());
        return new ProviderStartResult(true);
    }
    @PostMapping("/synthetic-turn")
    ProviderStartResult syntheticTurn(@RequestHeader(value="X-Realtime-Service", required=false) String credential,
            @RequestHeader(value="X-Realtime-Grant", required=false) String grant, @Valid @RequestBody Heartbeat event) {
        if (localDiagnosis == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        authenticateDiagnosis(credential, grant, event.accountId(), event.sessionId());
        var session = sessions.get(event.accountId(), event.sessionId());
        if (!"ACTIVE".equals(session.status())) throw new ResponseStatusException(HttpStatus.CONFLICT);
        return new ProviderStartResult(true);
    }
    private void authenticate(String credential, String grant, long accountId, UUID sessionId) {
        if (!enabled) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        checkCredentials(credential, grant, accountId, sessionId);
    }
    private void checkCredentials(String credential, String grant, long accountId, UUID sessionId) {
        if (!authorization.serviceCredential(credential) || grant == null || !authorization.verify(grant, accountId, sessionId)) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }
    private void authenticateDiagnosis(String credential, String grant, long accountId, UUID sessionId) {
        if (!enabled && localDiagnosis == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        checkCredentials(credential, grant, accountId, sessionId);
        if (localDiagnosis != null) localDiagnosis.requirePhone(accountId, sessionId);
    }
    @GetMapping("/{sessionId}/interview-context")
    com.fieldward.mentor.InterviewSessions.Context interviewContext(@RequestHeader(value="X-Realtime-Service",required=false) String credential,
            @RequestHeader(value="X-Realtime-Grant",required=false) String grant, @RequestParam long accountId, @PathVariable UUID sessionId) {
        authenticate(credential,grant,accountId,sessionId);
        return interviewSessions.context(accountId,sessionId);
    }
    @PostMapping("/heartbeat")
    RealtimeSessionService.SessionView heartbeat(@RequestHeader(value="X-Realtime-Service", required=false) String credential,
            @RequestHeader(value="X-Realtime-Grant", required=false) String grant, @Valid @RequestBody Heartbeat event) {
        authenticate(credential, grant, event.accountId(), event.sessionId());
        return sessions.heartbeat(event.accountId(), event.sessionId());
    }
    record CompletionGrantRequest(@Positive long accountId, @NotNull UUID sessionId) {}
    record CompletionGrant(String token) {}
    @PostMapping("/renew-grant")
    CompletionGrant renewGrant(@RequestHeader(value="X-Realtime-Service", required=false) String credential,
            @RequestHeader(value="X-Realtime-Grant", required=false) String grant, @Valid @RequestBody Heartbeat event) {
        authenticateDiagnosis(credential, grant, event.accountId(), event.sessionId());
        return new CompletionGrant(renewal.renew(event.accountId(), event.sessionId(), grant));
    }
    @PostMapping("/completion-grant")
    CompletionGrant completionGrant(@RequestHeader(value="X-Realtime-Service", required=false) String credential, @Valid @RequestBody CompletionGrantRequest request) {
        if (!enabled) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        if (!authorization.serviceCredential(credential)) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        var session = sessions.get(request.accountId(), request.sessionId());
        if (!java.util.Set.of("INTERVIEW", "DIAGNOSIS").contains(session.purpose()) || !"COMPLETED".equals(session.status()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "面试尚未结束");
        return new CompletionGrant(authorization.issue(request.accountId(), request.sessionId()));
    }
    record InterviewCompletion(@Positive long accountId, @NotNull UUID sessionId, @NotBlank @Size(max=150) String eventId, @NotNull com.fieldward.mentor.InterviewReports.Input report) {}
    @PostMapping("/interview-report")
    com.fieldward.mentor.InterviewReports.Report interviewReport(@RequestHeader(value="X-Realtime-Service", required=false) String credential, @RequestHeader(value="X-Realtime-Grant", required=false) String grant, @Valid @RequestBody InterviewCompletion event) {
        authenticate(credential, grant, event.accountId(), event.sessionId());
        return interviewReports.complete(event.accountId(), event.sessionId(), event.eventId(), event.report());
    }
    record DiagnosisCompletion(@Positive long accountId, @NotNull UUID sessionId, @NotBlank @Size(max=150) String eventId, @NotNull com.fieldward.mentor.DiagnosisReports.Input report, @NotNull @PositiveOrZero Long epoch) {}
    @PostMapping("/diagnosis-report")
    com.fieldward.mentor.DiagnosisReports.Report diagnosisReport(@RequestHeader(value="X-Realtime-Service", required=false) String credential, @RequestHeader(value="X-Realtime-Grant", required=false) String grant, @Valid @RequestBody DiagnosisCompletion event) {
        authenticate(credential, grant, event.accountId(), event.sessionId());
        return diagnosisReports.completeAtEpoch(event.accountId(), event.sessionId(), event.eventId(), event.report(), event.epoch());
    }
    record FinishDiagnosis(@Positive long accountId, @NotNull UUID sessionId, @NotBlank @Size(max=150) String requestId, @NotNull @PositiveOrZero Long epoch) {}
    record AtomicDiagnosis(@Positive long accountId, @NotNull UUID sessionId, @NotBlank @Size(max=150) String requestId, @NotBlank @Size(max=150) String eventId, @NotNull com.fieldward.mentor.DiagnosisReports.Input report, @NotNull @PositiveOrZero Long epoch) {}
    record RecoverDiagnosis(@Positive long accountId, @NotNull UUID sessionId, @NotNull UUID operationId, @NotBlank @Size(max=150) String requestId, @NotBlank @Size(max=150) String eventId, @NotNull com.fieldward.mentor.DiagnosisReports.Input report, @NotNull @PositiveOrZero Long epoch) {}
    @PostMapping("/diagnosis-recover-complete")
    com.fieldward.mentor.DiagnosisReports.Report recoverDiagnosis(@RequestHeader(value="X-Realtime-Service", required=false) String credential,
            @Valid @RequestBody RecoverDiagnosis event) {
        if (!enabled && localDiagnosis == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        if (!authorization.serviceCredential(credential)) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        if (localDiagnosis != null) {
            try { localDiagnosis.requirePhone(event.accountId(), event.sessionId()); }
            catch (ResponseStatusException error) {
                if (error.getStatusCode().value() == 404) throw new ResponseStatusException(HttpStatus.GONE, "诊断恢复已失效");
                throw error;
            }
        }
        return atomicCompletion.recover(event.accountId(), event.sessionId(), event.operationId(), event.requestId(), event.eventId(), event.epoch(), event.report());
    }
    @PostMapping("/diagnosis-complete")
    com.fieldward.mentor.DiagnosisReports.Report completeDiagnosis(@RequestHeader(value="X-Realtime-Service", required=false) String credential,
            @RequestHeader(value="X-Realtime-Grant", required=false) String grant, @Valid @RequestBody AtomicDiagnosis event) {
        authenticateDiagnosis(credential, grant, event.accountId(), event.sessionId());
        return atomicCompletion.complete(event.accountId(), event.sessionId(), event.requestId(), event.eventId(), event.epoch(), event.report());
    }
    @PostMapping("/diagnosis-finish")
    RealtimeSessionService.SessionView finishDiagnosis(@RequestHeader(value="X-Realtime-Service", required=false) String credential,
            @RequestHeader(value="X-Realtime-Grant", required=false) String grant, @Valid @RequestBody FinishDiagnosis event) {
        authenticate(credential, grant, event.accountId(), event.sessionId());
        return sessions.finishDiagnosisAtEpoch(event.accountId(), event.sessionId(), event.requestId(), event.epoch());
    }
    record DiagnosisOperation(@Positive long accountId, @NotNull UUID sessionId, @NotNull UUID operationId) {}
    record DiagnosisRegistered(long epoch) {}
    @PostMapping("/diagnosis-register")
    DiagnosisRegistered registerDiagnosis(@RequestHeader(value="X-Realtime-Service", required=false) String credential,
            @RequestHeader(value="X-Realtime-Grant", required=false) String grant, @Valid @RequestBody DiagnosisOperation event) {
        authenticateDiagnosis(credential, grant, event.accountId(), event.sessionId());
        return new DiagnosisRegistered(sessions.registerDiagnosisOperation(event.accountId(), event.sessionId(), event.operationId()));
    }
    record DiagnosisOperationOutcome(boolean cancelled, boolean completed) {}
    @PostMapping("/diagnosis-cancel-operation")
    DiagnosisOperationOutcome cancelDiagnosisOperation(@RequestHeader(value="X-Realtime-Service", required=false) String credential,
            @Valid @RequestBody DiagnosisOperation event) {
        if (!enabled && localDiagnosis == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        if (!authorization.serviceCredential(credential)) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        if (localDiagnosis != null) localDiagnosis.requirePhone(event.accountId(), event.sessionId());
        boolean cancelled = sessions.cancelDiagnosisOperation(event.accountId(), event.sessionId(), event.operationId());
        return new DiagnosisOperationOutcome(cancelled, !cancelled);
    }
    record CancelDiagnosis(@Positive long accountId, @NotNull UUID sessionId, @NotNull @PositiveOrZero Long epoch) {}
    record DiagnosisCancelled(boolean cancelled) {}
    @PostMapping("/diagnosis-cancel")
    DiagnosisCancelled cancelDiagnosis(@RequestHeader(value="X-Realtime-Service", required=false) String credential,
            @Valid @RequestBody CancelDiagnosis event) {
        if (!enabled) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        if (!authorization.serviceCredential(credential)) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        sessions.cancelDiagnosisEpoch(event.accountId(), event.sessionId(), event.epoch());
        return new DiagnosisCancelled(true);
    }
    @GetMapping("/{id}/context")
    Object context(@RequestHeader(value="X-Realtime-Service", required=false) String credential,
            @RequestHeader(value="X-Realtime-Grant", required=false) String grant, @RequestParam long accountId, @PathVariable UUID id) {
        authenticateDiagnosis(credential, grant, accountId, id);
        var session = sessions.get(accountId, id);
        if (!session.status().equals("ACTIVE")) throw new ResponseStatusException(HttpStatus.CONFLICT, "会话未进行");
        if ("DIAGNOSIS".equals(session.purpose())) return diagnosisReports.context(accountId, id);
        return session;
    }
    @PostMapping("/segment")
    RealtimeSessionService.SessionView segment(@RequestHeader(value="X-Realtime-Service", required=false) String credential,
            @RequestHeader(value="X-Realtime-Grant", required=false) String grant, @Valid @RequestBody Event event) {
        authenticate(credential, grant, event.accountId(), event.sessionId());
        return sessions.segment(event.accountId(), event.sessionId(), event.eventId(), event.segment());
    }
}
