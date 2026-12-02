package com.fieldward.realtime;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RealtimeDisabledTest {
    @Test void diagnosisIntentEndpointsRequireEnabledAndMatchingAccount() {
        var sessions=mock(RealtimeSessionService.class); var auth=mock(RealtimeAuthorization.class); var intents=mock(DiagnosisIntent.class);
        var account=mock(com.fieldward.account.AccountPrincipal.class); when(account.accountId()).thenReturn(42L);
        var disabled=new RealtimeController(sessions,auth); disabled.setIntents(intents);
        assertThatThrownBy(() -> disabled.issueIntent(account,new RealtimeController.AccountBinding("42"))).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        var enabled=new RealtimeController(sessions,auth,null,true); enabled.setIntents(intents); var id=java.util.UUID.randomUUID();
        assertThatThrownBy(() -> enabled.issueIntent(account,new RealtimeController.AccountBinding("43"))).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThatThrownBy(() -> enabled.startIntent(account,id,new RealtimeController.IntentStart("43","java-backend","PHONE"))).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThatThrownBy(() -> enabled.cancelIntent(account,id,new RealtimeController.AccountBinding("43"))).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        verifyNoInteractions(intents);
        enabled.issueIntent(account,new RealtimeController.AccountBinding("42"));
        enabled.startIntent(account,id,new RealtimeController.IntentStart("42","java-backend","PHONE"));
        enabled.cancelIntent(account,id,new RealtimeController.AccountBinding("42"));
        verify(intents).issue(42); verify(intents).start(42,id,"java-backend","PHONE"); verify(intents).cancel(42,id);
    }
    @Test void finishIsDisabledOverHttpAndDoesNotMutate() throws Exception {
        var sessions = mock(RealtimeSessionService.class);
        var authorization = mock(RealtimeAuthorization.class);
        var mvc = MockMvcBuilders.standaloneSetup(new RealtimeController(sessions, authorization))
                .setCustomArgumentResolvers(new org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver()).build();
        mvc.perform(post("/api/realtime/00000000-0000-0000-0000-000000000001/finish")
                .contentType(MediaType.APPLICATION_JSON).content("{\"requestId\":\"finish\"}"))
                .andExpect(status().isServiceUnavailable());
        verifyNoInteractions(sessions);
    }
    @Test void internalEndpointsAreDisabledOverHttp() throws Exception {
        var sessions = mock(RealtimeSessionService.class);
        var authorization = mock(RealtimeAuthorization.class);
        var mvc = MockMvcBuilders.standaloneSetup(new RealtimeInternalController(sessions, authorization)).build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/internal/realtime/00000000-0000-0000-0000-000000000001/context?accountId=1"))
                .andExpect(status().isServiceUnavailable());
        mvc.perform(post("/api/internal/realtime/segment").contentType(MediaType.APPLICATION_JSON)
                .content("{\"accountId\":1,\"sessionId\":\"00000000-0000-0000-0000-000000000001\",\"eventId\":\"event\",\"segment\":0}"))
                .andExpect(status().isServiceUnavailable());
        mvc.perform(post("/api/internal/realtime/completion-grant").contentType(MediaType.APPLICATION_JSON)
                .content("{\"accountId\":1,\"sessionId\":\"00000000-0000-0000-0000-000000000001\"}"))
                .andExpect(status().isServiceUnavailable());
        mvc.perform(post("/api/internal/realtime/diagnosis-report").contentType(MediaType.APPLICATION_JSON)
                .content("{\"accountId\":1,\"sessionId\":\"00000000-0000-0000-0000-000000000001\",\"eventId\":\"event\",\"epoch\":0,\"report\":{\"directionId\":\"java-backend\",\"summary\":\"summary\",\"findings\":[]}}"))
                .andExpect(status().isServiceUnavailable());
        verifyNoInteractions(sessions);
    }
    @Test void providerStartRequiresBothCredentials() {
        var sessions = mock(RealtimeSessionService.class);
        var authorization = mock(RealtimeAuthorization.class);
        var id = java.util.UUID.randomUUID();
        var controller = new RealtimeInternalController(sessions, authorization, true);
        var event = new RealtimeInternalController.Heartbeat(42, id);
        assertThatThrownBy(() -> controller.providerStart("bad", "grant", event)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        when(authorization.serviceCredential("service")).thenReturn(true);
        assertThatThrownBy(() -> controller.providerStart("service", "bad", event)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        verifyNoInteractions(sessions);
        when(authorization.verify("grant", 42, id)).thenReturn(true);
        controller.providerStart("service", "grant", event);
        verify(sessions).markProviderStarted(42, id);
    }
    @Test void interviewStartBindsJobAndSelectedResumeWhenEnabled() {
        var sessions = mock(RealtimeSessionService.class);
        var authorization = mock(RealtimeAuthorization.class);
        var diagnosis = mock(com.fieldward.mentor.DiagnosisSessions.class);
        var interviews = mock(com.fieldward.mentor.InterviewSessions.class);
        var account = mock(com.fieldward.account.AccountPrincipal.class);
        when(account.accountId()).thenReturn(42L);
        var controller = new RealtimeController(sessions, authorization, diagnosis, interviews, true);
        controller.start(account, new RealtimeController.Start("INTERVIEW", "PHONE", "request", null, 7L, 8L, "42"));
        verify(interviews).start(42,"PHONE","request",7L,8L,null);
        assertThatThrownBy(() -> controller.start(account,new RealtimeController.Start("INTERVIEW", "PHONE", "other", null, 7L, 8L, "43")))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        verifyNoMoreInteractions(interviews);
        verifyNoInteractions(sessions);
    }
    @Test void interviewContextRequiresServiceCredentialAndSessionGrant() {
        var sessions = mock(RealtimeSessionService.class);
        var authorization = mock(RealtimeAuthorization.class);
        var interviews = mock(com.fieldward.mentor.InterviewSessions.class);
        var id = java.util.UUID.randomUUID();
        var controller = new RealtimeInternalController(sessions, authorization, null, null, null, interviews, true);
        when(authorization.serviceCredential("secret")).thenReturn(true);
        when(authorization.verify("grant",42,id)).thenReturn(true);
        assertThatThrownBy(() -> controller.interviewContext("bad","grant",42,id)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThatThrownBy(() -> controller.interviewContext("secret","bad",42,id)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        verifyNoInteractions(interviews);
        controller.interviewContext("secret","grant",42,id);
        verify(interviews).context(42,id);
    }
    @Test void diagnosisStartUsesAtomicDirectionBindingWhenEnabled() {
        var sessions = mock(RealtimeSessionService.class);
        var authorization = mock(RealtimeAuthorization.class);
        var diagnosis = mock(com.fieldward.mentor.DiagnosisSessions.class);
        var account = mock(com.fieldward.account.AccountPrincipal.class);
        when(account.accountId()).thenReturn(42L);
        var controller = new RealtimeController(sessions, authorization, diagnosis, true);
        assertThatThrownBy(() -> controller.start(account, new RealtimeController.Start("DIAGNOSIS", "PHONE", "wrong", "java-backend", null, null, "43")))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThatThrownBy(() -> controller.start(account, new RealtimeController.Start("SKILLS", "PHONE", "wrong", null, null, null, "43")))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        verifyNoInteractions(diagnosis);
        assertThatThrownBy(() -> controller.start(account, new RealtimeController.Start("DIAGNOSIS", "PHONE", "request", "java-backend", null, null, "42"))).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        verifyNoInteractions(diagnosis);
        verifyNoInteractions(sessions);
    }
    @Test void diagnosisContextRequiresBothCredentialsAndUsesBoundAccount() {
        var sessions = mock(RealtimeSessionService.class);
        var authorization = mock(RealtimeAuthorization.class);
        var reports = mock(com.fieldward.mentor.DiagnosisReports.class);
        var id = java.util.UUID.randomUUID();
        var controller = new RealtimeInternalController(sessions, authorization, null, reports, true);
        assertThatThrownBy(() -> controller.context("bad", "grant", 42, id)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        verifyNoInteractions(sessions, reports);
        when(authorization.serviceCredential("service")).thenReturn(true);
        when(authorization.verify("grant", 42, id)).thenReturn(true);
        when(sessions.get(42, id)).thenReturn(new RealtimeSessionService.SessionView(id, "DIAGNOSIS", "PHONE", "ACTIVE", 0, ""));
        var context = new com.fieldward.mentor.DiagnosisReports.Context("DIAGNOSIS", "java", "resume", java.util.List.of());
        when(reports.context(42, id)).thenReturn(context);
        assertThat(controller.context("service", "grant", 42, id)).isEqualTo(context);
        assertThatThrownBy(() -> controller.context("service", "grant", 43, id)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        verify(reports).context(42, id);
    }
    @Test void cleanupIsNotScheduled() throws Exception {
        assertThat(RealtimeSessionService.class.getMethod("expire").getAnnotation(Scheduled.class)).isNull();
    }
}
