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
    record Admission(@Positive long accountId, @NotNull UUID sessionId) {}
    record Accepted(boolean accepted) {}
    @PostMapping("/consume-grant")
    Accepted consume(@RequestHeader(value="X-Realtime-Service", required=false) String credential,
                     @RequestHeader(value="X-Realtime-Grant", required=false) String grant,
                     @Valid @RequestBody Admission request) {
        if (!enabled && localDiagnosis == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        if (!authorization.serviceCredential(credential) || grant == null || !authorization.verify(grant, request.accountId(), request.sessionId()))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        if (localDiagnosis != null) localDiagnosis.requirePhone(request.accountId(), request.sessionId());
        consumption.consume(request.accountId(), request.sessionId(), grant);
        return new Accepted(true);
    }
}
