package com.fieldward.realtime;

import com.fieldward.account.AccountPrincipal;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.FilterType;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class LocalDiagnosisProfileTest {
    @TestConfiguration(proxyBeanMethods = false)
    @ComponentScan(basePackageClasses = RealtimeController.class, useDefaultFilters = false,
        includeFilters = @ComponentScan.Filter(type = FilterType.REGEX,
            pattern = ".*\\.(LocalDiagnosisExperiment|RealtimeController|RealtimeGrantAdmissionController|RealtimeInternalController)"))
    static class Controllers {}

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
        .withUserConfiguration(Controllers.class)
        .withBean(org.springframework.jdbc.core.JdbcTemplate.class, () -> mock(org.springframework.jdbc.core.JdbcTemplate.class))
        .withBean(RealtimeSessionService.class, () -> mock(RealtimeSessionService.class))
        .withBean(RealtimeAuthorization.class, () -> mock(RealtimeAuthorization.class))
        .withBean(DiagnosisIntent.class, () -> mock(DiagnosisIntent.class))
        .withBean(RealtimeGrantRenewal.class, () -> mock(RealtimeGrantRenewal.class))
        .withBean(RealtimeGrantConsumption.class, () -> mock(RealtimeGrantConsumption.class))
        .withBean(com.fieldward.mentor.DiagnosisSessions.class, () -> mock(com.fieldward.mentor.DiagnosisSessions.class))
        .withBean(com.fieldward.mentor.InterviewSessions.class, () -> mock(com.fieldward.mentor.InterviewSessions.class))
        .withBean(com.fieldward.mentor.DiagnosisReports.class, () -> mock(com.fieldward.mentor.DiagnosisReports.class))
        .withBean(com.fieldward.mentor.InterviewReports.class, () -> mock(com.fieldward.mentor.InterviewReports.class))
        .withBean(com.fieldward.mentor.DiagnosisAtomicCompletion.class, () -> mock(com.fieldward.mentor.DiagnosisAtomicCompletion.class));

    @Test void localDiagnosisAllowsSelectedModesAndAuthenticatedGrantAdmissionOnly() {
        runner.withPropertyValues("spring.profiles.active=local-diagnosis", "server.address=127.0.0.1").run(context -> {
            var account = mock(AccountPrincipal.class);
            when(account.accountId()).thenReturn(42L);
            var controller = context.getBean(RealtimeController.class);
            var intents = context.getBean(DiagnosisIntent.class);
            var id = UUID.randomUUID();
            when(intents.issue(42L)).thenReturn(id);
            assertThat(controller.issueIntent(account, new RealtimeController.AccountBinding("42")).id()).isEqualTo(id);
            controller.startIntent(account, id, new RealtimeController.IntentStart("42", "java-backend", "PHONE"));
            verify(intents).start(42L, id, "java-backend", "PHONE");
            controller.startIntent(account,id,new RealtimeController.IntentStart("42","java-backend","VIDEO"));
            verify(intents).start(42L,id,"java-backend","VIDEO");
            assertThatThrownBy(() -> controller.startIntent(account, id, new RealtimeController.IntentStart("42","java-backend","OTHER"))).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> controller.finish(account, id, new RealtimeController.Finish("skip-report"))).isInstanceOf(ResponseStatusException.class);
            var auth = context.getBean(RealtimeAuthorization.class);
            when(auth.serviceCredential("secret")).thenReturn(true);
            when(auth.verify("grant",42,id)).thenReturn(true);
            var sessions = context.getBean(RealtimeSessionService.class);
            when(sessions.get(42,id)).thenReturn(new RealtimeSessionService.SessionView(id,"DIAGNOSIS","PHONE","ACTIVE",0,""));
            var db = context.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
            when(db.queryForList(anyString(),eq(String.class),eq(id),eq(42L))).thenReturn(java.util.List.of("PHONE"));
            var admission = context.getBean(RealtimeGrantAdmissionController.class);
            assertThat(admission.consume("secret","grant",new RealtimeGrantAdmissionController.Admission(42,id)).accepted()).isTrue();
            var internal = context.getBean(RealtimeInternalController.class);
            assertThatThrownBy(() -> internal.providerStart("secret","grant",new RealtimeInternalController.Heartbeat(42,id))).isInstanceOf(ResponseStatusException.class);
            when(sessions.get(42,id)).thenReturn(new RealtimeSessionService.SessionView(id,"DIAGNOSIS","VIDEO","ACTIVE",0,""));
            when(db.queryForList(anyString(),eq(String.class),eq(id),eq(42L))).thenReturn(java.util.List.of("DENIED"));
            var operation = UUID.randomUUID();
            assertThatThrownBy(() -> internal.cancelDiagnosisOperation("secret", new RealtimeInternalController.DiagnosisOperation(42,id,operation))).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> internal.recoverDiagnosis("secret", new RealtimeInternalController.RecoverDiagnosis(42,id,operation,"f","r",null,0L))).isInstanceOf(ResponseStatusException.class);
            when(db.queryForList(anyString(),eq(String.class),eq(id),eq(42L))).thenReturn(java.util.List.of());
            when(sessions.get(42,id)).thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND));
            assertThatThrownBy(() -> internal.recoverDiagnosis("secret",new RealtimeInternalController.RecoverDiagnosis(42,id,operation,"f","r",null,0L)))
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode().value()).isEqualTo(410));
            assertThatThrownBy(() -> internal.interviewContext("secret","grant",42,id)).isInstanceOf(ResponseStatusException.class);
        });
    }

    @Test void localProfileCannotEnableOnPublicListener() {
        runner.withPropertyValues("spring.profiles.active=local-diagnosis", "server.address=0.0.0.0").run(context ->
            assertThat(context).hasFailed());
    }
}
