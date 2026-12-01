package com.fieldward.realtime;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RealtimeInternalControllerTest {
    @Test void grantAdmissionRequiresServiceCredentialAndMatchingGrant() {
        var consumption = mock(RealtimeGrantConsumption.class);
        String secret = "01234567890123456789012345678901";
        var auth = new RealtimeAuthorization(secret, Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        UUID id = UUID.randomUUID();
        var controller = new RealtimeGrantAdmissionController(consumption, auth, true);
        var request = new RealtimeGrantAdmissionController.Admission(42, id);
        assertThatThrownBy(() -> controller.consume("bad", auth.issue(42,id), request)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> controller.consume(secret, auth.issue(43,id), request)).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(consumption);
        String token = auth.issue(42,id);
        controller.consume(secret, token, request);
        verify(consumption).consume(42,id,token);
    }
    @Test void recoveryCompletionRequiresServiceCredential() {
        var sessions = mock(RealtimeSessionService.class);
        var atomic = mock(com.fieldward.mentor.DiagnosisAtomicCompletion.class);
        String secret = "01234567890123456789012345678901";
        var auth = new RealtimeAuthorization(secret, Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        UUID session = UUID.randomUUID(), operation = UUID.randomUUID();
        var controller = new RealtimeInternalController(sessions, auth, null, null, null, null, atomic, true);
        var input = new com.fieldward.mentor.DiagnosisReports.Input("java", "summary", java.util.List.of(), null);
        var request = new RealtimeInternalController.RecoverDiagnosis(42, session, operation, "finish", "event", input, 0L);
        assertThatThrownBy(() -> controller.recoverDiagnosis("wrong", request)).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(atomic);
        controller.recoverDiagnosis(secret, request);
        verify(atomic).recover(42, session, operation, "finish", "event", 0, input);
    }
    @Test void atomicCompletionRequiresServiceAndScopedGrant() {
        var sessions = mock(RealtimeSessionService.class);
        var atomic = mock(com.fieldward.mentor.DiagnosisAtomicCompletion.class);
        String secret = "01234567890123456789012345678901";
        var auth = new RealtimeAuthorization(secret, Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        UUID id = UUID.randomUUID();
        var controller = new RealtimeInternalController(sessions, auth, null, null, null, null, atomic, true);
        var input = new com.fieldward.mentor.DiagnosisReports.Input("java", "summary", java.util.List.of(), null);
        var event = new RealtimeInternalController.AtomicDiagnosis(42, id, "finish", "event", input, 0L);
        assertThatThrownBy(() -> controller.completeDiagnosis("wrong", auth.issue(42,id), event)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> controller.completeDiagnosis(secret, auth.issue(43,id), event)).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(atomic);
        controller.completeDiagnosis(secret, auth.issue(42,id), event);
        verify(atomic).complete(42,id,"finish","event",0,input);
    }
    @Test void renewalRequiresCredentialAndBoundUnexpiredGrantAndActiveSession() {
        var sessions = mock(RealtimeSessionService.class);
        String secret = "01234567890123456789012345678901";
        var auth = new RealtimeAuthorization(secret, Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        UUID id = UUID.randomUUID();
        var event = new RealtimeInternalController.Heartbeat(42, id);
        var renewal = mock(RealtimeGrantRenewal.class);
        var controller = new RealtimeInternalController(sessions, auth, null, null, renewal, true);
        String old = auth.issue(42, id);
        assertThatThrownBy(() -> controller.renewGrant("wrong", old, event)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> controller.renewGrant(secret, auth.issue(43, id), event)).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(sessions);
        when(renewal.renew(42, id, old)).thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT));
        assertThatThrownBy(() -> controller.renewGrant(secret, old, event)).isInstanceOf(ResponseStatusException.class);
        reset(renewal);
        String next = auth.issue(42, id);
        when(renewal.renew(42, id, old)).thenReturn(next);
        var fresh = controller.renewGrant(secret, old, event);
        assertThat(fresh.token()).isNotEqualTo(old);
        assertThat(auth.verify(fresh.token(), 42, id)).isTrue();
        verify(renewal).renew(42, id, old);
    }
    @Test void heartbeatRequiresServiceCredentialAndScopedGrant() {
        var sessions = mock(RealtimeSessionService.class);
        String secret = "01234567890123456789012345678901";
        var auth = new RealtimeAuthorization(secret, Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        UUID id = UUID.randomUUID();
        var request = new RealtimeInternalController.Heartbeat(42, id);
        var disabled = new RealtimeInternalController(sessions, auth, false);
        assertThatThrownBy(() -> disabled.heartbeat(secret, auth.issue(42, id), request)).isInstanceOf(ResponseStatusException.class);
        var enabled = new RealtimeInternalController(sessions, auth, true);
        assertThatThrownBy(() -> enabled.heartbeat("wrong", auth.issue(42, id), request)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> enabled.heartbeat(secret, auth.issue(43, id), request)).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(sessions);
        enabled.heartbeat(secret, auth.issue(42, id), request);
        verify(sessions).heartbeat(42, id);
    }
    @Test void userSessionCannotSubmitStructuredFindingsWithoutServiceCredential() throws Exception {
        var sessions=mock(RealtimeSessionService.class);
        var reports=mock(com.fieldward.mentor.InterviewReports.class);
        String secret="01234567890123456789012345678901";
        var auth=new RealtimeAuthorization(secret,Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"),ZoneOffset.UTC));
        UUID id=UUID.randomUUID();
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new RealtimeInternalController(sessions,auth,reports,true)).build();
        String payload="""
            {"accountId":42,"sessionId":"%s","eventId":"event","report":{"target":"目标","summary":"反馈","topics":[{"question":"问题","answerHighlights":"要点","feedback":"建议"}],"findings":[{"capabilityId":"sql","outcome":"PASSED","topicIndex":0}]}}
            """.formatted(id);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/internal/realtime/interview-report")
                .session(new org.springframework.mock.web.MockHttpSession()).header("X-Realtime-Grant",auth.issue(42,id))
                .contentType("application/json").content(payload))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());
        verifyNoInteractions(reports);
    }
    @Test void reportHandoffRequiresEnabledServiceAndSessionBoundGrant() {
        var sessions = mock(RealtimeSessionService.class);
        var reports = mock(com.fieldward.mentor.InterviewReports.class);
        String secret = "01234567890123456789012345678901";
        var auth = new RealtimeAuthorization(secret, Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        UUID id = UUID.randomUUID();
        var report = new com.fieldward.mentor.InterviewReports.Input("目标", "反馈", java.util.List.of(new com.fieldward.mentor.InterviewReports.Topic("问题", "要点", "建议")), java.util.List.of(new com.fieldward.mentor.InterviewReports.Finding("sql", "PASSED", 0)));
        var event = new RealtimeInternalController.InterviewCompletion(42, id, "event", report);
        var disabled = new RealtimeInternalController(sessions, auth, reports, false);
        assertThatThrownBy(() -> disabled.interviewReport(secret, auth.issue(42,id), event)).isInstanceOf(ResponseStatusException.class);
        var enabled = new RealtimeInternalController(sessions, auth, reports, true);
        assertThatThrownBy(() -> enabled.interviewReport(null, auth.issue(42,id), event)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> enabled.interviewReport(secret, null, event)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> enabled.interviewReport(secret, auth.issue(43,id), event)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> enabled.interviewReport("wrong", auth.issue(42,id), event)).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(reports);
        enabled.interviewReport(secret, auth.issue(42,id), event);
        verify(reports).complete(42,id,"event",report);
    }
    @Test void diagnosisReportHandoffRequiresEnabledServiceAndBoundGrant() {
        var sessions = mock(RealtimeSessionService.class);
        var interviews = mock(com.fieldward.mentor.InterviewReports.class);
        var reports = mock(com.fieldward.mentor.DiagnosisReports.class);
        String secret = "01234567890123456789012345678901";
        var auth = new RealtimeAuthorization(secret, Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        UUID id = UUID.randomUUID();
        var input = new com.fieldward.mentor.DiagnosisReports.Input("java-backend", "summary", java.util.List.of(), null);
        var event = new RealtimeInternalController.DiagnosisCompletion(42, id, "event", input, 0L);
        var disabled = new RealtimeInternalController(sessions, auth, interviews, reports, false);
        assertThatThrownBy(() -> disabled.diagnosisReport(secret, auth.issue(42,id), event)).isInstanceOf(ResponseStatusException.class);
        var enabled = new RealtimeInternalController(sessions, auth, interviews, reports, true);
        assertThatThrownBy(() -> enabled.diagnosisReport(secret, auth.issue(43,id), event)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> enabled.diagnosisReport("wrong", auth.issue(42,id), event)).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(reports);
        enabled.diagnosisReport(secret, auth.issue(42,id), event);
        verify(reports).completeAtEpoch(42,id,"event",input,0L);
    }
    @Test void completedInterviewCanRenewGrantForReportRetries() {
        var sessions = mock(RealtimeSessionService.class);
        var reports = mock(com.fieldward.mentor.InterviewReports.class);
        String secret = "01234567890123456789012345678901";
        var auth = new RealtimeAuthorization(secret, Clock.fixed(Instant.parse("2026-01-01T00:10:00Z"), ZoneOffset.UTC));
        var controller = new RealtimeInternalController(sessions, auth, reports, true);
        UUID id = UUID.randomUUID();
        var event = new RealtimeInternalController.CompletionGrantRequest(42, id);
        when(sessions.get(42,id)).thenReturn(new RealtimeSessionService.SessionView(id, "INTERVIEW", "PHONE", "COMPLETED", 1, ""));
        assertThatThrownBy(() -> controller.completionGrant("wrong", event)).isInstanceOf(ResponseStatusException.class);
        var grant = controller.completionGrant(secret,event);
        assertThat(auth.verify(grant.token(),42,id)).isTrue();
        assertThat(auth.verify(grant.token(),43,id)).isFalse();
        when(sessions.get(43,id)).thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> controller.completionGrant(secret,new RealtimeInternalController.CompletionGrantRequest(43,id))).isInstanceOf(ResponseStatusException.class);
        when(sessions.get(42,id)).thenReturn(new RealtimeSessionService.SessionView(id, "DIAGNOSIS", "PHONE", "COMPLETED", 1, ""));
        assertThat(auth.verify(controller.completionGrant(secret,event).token(),42,id)).isTrue();
        when(sessions.get(42,id)).thenReturn(new RealtimeSessionService.SessionView(id, "INTERVIEW", "PHONE", "ACTIVE", 1, ""));
        assertThatThrownBy(() -> controller.completionGrant(secret,event)).isInstanceOf(ResponseStatusException.class);
    }
    @Test void diagnosisCancellationUsesServiceCredentialAndScopedEpoch() {
        var sessions = mock(RealtimeSessionService.class);
        var reports = mock(com.fieldward.mentor.DiagnosisReports.class);
        String secret = "01234567890123456789012345678901";
        var auth = new RealtimeAuthorization(secret, Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        var enabled = new RealtimeInternalController(sessions, auth, null, reports, true);
        UUID id = UUID.randomUUID();
        var event = new RealtimeInternalController.CancelDiagnosis(42, id, 9L);
        assertThatThrownBy(() -> enabled.cancelDiagnosis("wrong", event)).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(sessions);
        assertThat(enabled.cancelDiagnosis(secret, event).cancelled()).isTrue();
        verify(sessions).cancelDiagnosisEpoch(42, id, 9);
        var disabled = new RealtimeInternalController(sessions, auth, null, reports, false);
        assertThatThrownBy(() -> disabled.cancelDiagnosis(secret, event)).isInstanceOf(ResponseStatusException.class);
    }
    @Test void diagnosisOperationsRequireServiceCredentialAndRegistrationGrant() {
        var sessions = mock(RealtimeSessionService.class);
        String secret = "01234567890123456789012345678901";
        var auth = new RealtimeAuthorization(secret, Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        UUID id = UUID.randomUUID(), operation = UUID.randomUUID();
        var event = new RealtimeInternalController.DiagnosisOperation(42, id, operation);
        var disabled = new RealtimeInternalController(sessions, auth, false);
        assertThatThrownBy(() -> disabled.registerDiagnosis(secret, auth.issue(42,id), event)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> disabled.cancelDiagnosisOperation(secret, event)).isInstanceOf(ResponseStatusException.class);
        var enabled = new RealtimeInternalController(sessions, auth, true);
        assertThatThrownBy(() -> enabled.registerDiagnosis(secret, auth.issue(43,id), event)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> enabled.registerDiagnosis("wrong", auth.issue(42,id), event)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> enabled.cancelDiagnosisOperation("wrong", event)).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(sessions);
        when(sessions.registerDiagnosisOperation(42,id,operation)).thenReturn(3L);
        assertThat(enabled.registerDiagnosis(secret, auth.issue(42,id), event).epoch()).isEqualTo(3);
        when(sessions.cancelDiagnosisOperation(42,id,operation)).thenReturn(true, false);
        assertThat(enabled.cancelDiagnosisOperation(secret,event).cancelled()).isTrue();
        assertThat(enabled.cancelDiagnosisOperation(secret,event).completed()).isTrue();
        verify(sessions, times(2)).cancelDiagnosisOperation(42,id,operation);
    }
    @Test void requiresServiceCredentialAndBoundGrant() {
        var service = mock(RealtimeSessionService.class);
        String secret = "01234567890123456789012345678901";
        var auth = new RealtimeAuthorization(secret, Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        var controller = new RealtimeInternalController(service, auth, true);
        UUID id = UUID.randomUUID();
        var event = new RealtimeInternalController.Event(42, id, "event", 0);
        String grant = auth.issue(42, id);
        assertThatThrownBy(() -> controller.segment("wrong", grant, event)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> controller.segment(secret, auth.issue(43, id), event)).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(service);
        when(service.get(42, id)).thenReturn(new RealtimeSessionService.SessionView(id, "DIAGNOSIS", "PHONE", "PAUSED", 1, "saved"));
        assertThatThrownBy(() -> controller.context(secret, grant, 42, id)).isInstanceOf(ResponseStatusException.class);
        when(service.get(42, id)).thenReturn(new RealtimeSessionService.SessionView(id, "INTERVIEW", "PHONE", "ACTIVE", 1, "saved"));
        assertThat(((RealtimeSessionService.SessionView) controller.context(secret, grant, 42, id)).summary()).isEqualTo("saved");
        controller.segment(secret, grant, event);
        verify(service).segment(42, id, "event", 0);
    }
}
