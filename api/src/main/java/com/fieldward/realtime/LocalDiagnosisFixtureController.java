package com.fieldward.realtime;

import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** A real request with fictional data still has a cost. Record the gate before dispatch. */
@RestController
@Profile("local-diagnosis")
@ConditionalOnProperty(name="fieldward.realtime.diagnosis-fixtures", havingValue="true")
class LocalDiagnosisFixtureController {
    private final LocalDiagnosisExperiment experiment;
    private final RealtimeAuthorization auth;
    private final RealtimeGrantConsumption admission;
    private final RealtimeSessionService sessions;

    LocalDiagnosisFixtureController(LocalDiagnosisExperiment experiment, RealtimeAuthorization auth,
                                    RealtimeGrantConsumption admission, RealtimeSessionService sessions) {
        this.experiment = experiment;
        this.auth = auth;
        this.admission = admission;
        this.sessions = sessions;
    }

    @PostMapping("/api/internal/realtime/local-diagnosis-fixture-start")
    RealtimeInternalController.ProviderStartResult start(
            @RequestHeader(value="X-Realtime-Service", required=false) String credential,
            @RequestHeader(value="X-Realtime-Grant", required=false) String grant,
            @Valid @RequestBody RealtimeInternalController.Heartbeat request) {
        var owner = request.accountId();
        var session = request.sessionId();
        if (!auth.serviceCredential(credential) || grant == null || !auth.verify(grant, owner, session))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        if (!"PHONE".equals(experiment.requireLocal(owner, session)))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        admission.requireAdmitted(owner, session, grant);
        sessions.markProviderStarted(owner, session);
        return new RealtimeInternalController.ProviderStartResult(true);
    }
}
