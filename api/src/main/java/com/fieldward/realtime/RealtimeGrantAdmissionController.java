package com.fieldward.realtime;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Experimental admission endpoint; production remains disabled. */
@RestController
@RequestMapping("/api/internal/realtime")
class RealtimeGrantAdmissionController {
    private final RealtimeGrantConsumption consumption;
    private final RealtimeAuthorization authorization;
    private final boolean enabled;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LocalDiagnosisExperiment localDiagnosis;
    @Autowired RealtimeGrantAdmissionController(RealtimeGrantConsumption consumption, RealtimeAuthorization authorization) {
        this(consumption, authorization, false);
    }
    RealtimeGrantAdmissionController(RealtimeGrantConsumption consumption, RealtimeAuthorization authorization, boolean enabled) {
        this.consumption=consumption; this.authorization=authorization; this.enabled=enabled;
    }
    record Admission(@Positive long accountId, @NotNull UUID sessionId, String mode, LocalCallLighting lighting, LocalCallFraming framing) {
        Admission(long account, UUID id) { this(account,id,null,null,null); }
    }
    record Accepted(boolean accepted) {}
    @PostMapping("/consume-grant")
    @org.springframework.transaction.annotation.Transactional
    public Accepted consume(@RequestHeader(value="X-Realtime-Service", required=false) String credential,
                     @RequestHeader(value="X-Realtime-Grant", required=false) String grant,
                     @Valid @RequestBody Admission request) {
        if (!enabled && localDiagnosis == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        if (!authorization.serviceCredential(credential) || grant == null || !authorization.verify(grant, request.accountId(), request.sessionId()))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        if (localDiagnosis != null) {
            String storedMode = localDiagnosis.requireLocal(request.accountId(),request.sessionId());
            String requestedMode = request.mode() == null ? "PHONE" : request.mode();
            if (!storedMode.equals(requestedMode) || ("VIDEO".equals(requestedMode) != (request.lighting() != null))
                    || ("PHONE".equals(storedMode) && request.framing()!=null))
                throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        consumption.consume(request.accountId(), request.sessionId(), grant);
        if (localDiagnosis != null && request.lighting() != null) localDiagnosis.recordMedia(request.sessionId(), request.lighting(), request.framing());
        return new Accepted(true);
    }
}
