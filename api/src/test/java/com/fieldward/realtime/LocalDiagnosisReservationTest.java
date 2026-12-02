package com.fieldward.realtime;

import com.fieldward.PostgresIntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;

@ActiveProfiles("local-diagnosis")
@org.springframework.test.context.TestPropertySource(properties="fieldward.realtime.secret=synthetic-test-secret-32-bytes-minimum")
class LocalDiagnosisReservationTest extends PostgresIntegrationTest {
    @Autowired DiagnosisIntent intents;
    @Autowired RealtimeSessionService sessions;
    @Autowired JdbcTemplate db;
    @Autowired RealtimeController controller;
    @Autowired RealtimeInternalController internal;
    @Autowired RealtimeGrantAdmissionController admission;
    @Autowired RealtimeAuthorization authorization;
    private static final String SECRET = "synthetic-test-secret-32-bytes-minimum";

    private long studentWithDirection() {
        long owner = db.queryForObject("""
                INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?, 'Synthetic','hash','STUDENT') RETURNING id
                """, Long.class, UUID.randomUUID() + "@test.invalid");
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", owner);
        long assessment = db.queryForObject("""
                INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt)
                VALUES (?,1,'java-backend',?,'WAITING_TEXT',1) RETURNING id
                """, Long.class, owner, "a".repeat(64));
        db.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?)",owner,assessment);
        return owner;
    }

    @Test void forwardMigrationPreservesAnExistingPausedPhoneCheckpoint() throws Exception {
        try (var postgres = io.zonky.test.db.postgres.embedded.EmbeddedPostgres.start()) {
            var source = postgres.getPostgresDatabase();
            org.flywaydb.core.Flyway.configure().dataSource(source).baselineVersion("1").load().baseline();
            org.flywaydb.core.Flyway.configure().dataSource(source).target("59").load().migrate();
            var legacy = new JdbcTemplate(source);
            long owner = legacy.queryForObject("""
                    INSERT INTO accounts(email,display_name,password_hash,role)
                    VALUES ('migration@test.invalid','Migration','fixture','STUDENT') RETURNING id
                    """,Long.class);
            var session = UUID.randomUUID();
            legacy.update("""
                    INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status,local_synthetic,
                                                  revision,summary,local_diagnosis_question)
                    VALUES (?,?,'v59','DIAGNOSIS','PHONE','PAUSED',true,1,'已保存一轮','接下来如何验证？')
                    """,session,owner);
            org.flywaydb.core.Flyway.configure().dataSource(source).target("63").load().migrate();
            assertThat(legacy.queryForObject("""
                    SELECT count(*) FROM realtime_sessions WHERE id=? AND mode='PHONE' AND status='PAUSED'
                    AND revision=1 AND summary='已保存一轮' AND local_diagnosis_question='接下来如何验证？'
                    AND local_diagnosis_lighting IS NULL AND local_video_framing IS NULL
                    """,Integer.class,session)).isOne();
        }
    }

    @Test void idleVideoExpiryInvalidatesTheRegisteredOperation() {
        long owner = studentWithDirection();
        var session = intents.start(owner,intents.issue(owner),"java-backend","VIDEO").id();
        var operation = UUID.randomUUID();
        long epoch = sessions.registerDiagnosisOperation(owner,session,operation);
        db.update("UPDATE realtime_sessions SET updated_at=now()-interval '31 minutes' WHERE id=?",session);
        sessions.expire();
        assertThat(sessions.get(owner,session).status()).isEqualTo("PAUSED");
        assertThatThrownBy(() -> sessions.authorizeDiagnosisRecovery(owner,session,operation,epoch))
                .isInstanceOf(ResponseStatusException.class);
    }

    @Test void videoAdmissionBindsModeBeforeSpendingGrantAndSavesOnlyLightingAdvice() throws Exception {
        long owner = studentWithDirection();
        var intent = intents.issue(owner);
        var video = intents.start(owner,intent,"java-backend","VIDEO").id();
        var grant = authorization.issue(owner,video);
        var json = new tools.jackson.databind.ObjectMapper();
        var payload = json.createObjectNode().put("accountId",owner).put("sessionId",video.toString());
        var wrongMode = json.treeToValue(payload.put("mode","PHONE"),RealtimeGrantAdmissionController.Admission.class);
        assertThatThrownBy(() -> admission.consume(SECRET,grant,wrongMode)).isInstanceOf(ResponseStatusException.class);
        var missingLight = json.treeToValue(payload.put("mode","VIDEO"),RealtimeGrantAdmissionController.Admission.class);
        assertThatThrownBy(() -> admission.consume(SECRET,grant,missingLight)).isInstanceOf(ResponseStatusException.class);
        var valid = json.treeToValue(payload.put("lighting","DARK").put("framing","TILTED"),RealtimeGrantAdmissionController.Admission.class);
        assertThat(admission.consume(SECRET,grant,valid).accepted()).isTrue();
        var replay = json.treeToValue(payload.put("lighting","BRIGHT"),RealtimeGrantAdmissionController.Admission.class);
        assertThatThrownBy(() -> admission.consume(SECRET,grant,replay)).isInstanceOf(ResponseStatusException.class);
        var operation = UUID.randomUUID();
        var epoch = sessions.registerDiagnosisOperation(owner,video,operation);
        var input = new com.fieldward.mentor.DiagnosisReports.Input("java-backend","测试",java.util.List.of(),"不应替换亮度提示");
        var event = new RealtimeInternalController.RecoverDiagnosis(owner,video,operation,"finish","report",input,epoch);
        var report = internal.recoverDiagnosis(SECRET,event);
        assertThat(report.presentation()).contains("单帧亮度","整体偏暗","肩线","机位");
        assertThat(report.findings()).isEmpty();
        assertThat(db.queryForObject("SELECT input->>'presentationAdvice' FROM diagnosis_reports WHERE session_id=?",String.class,video))
                .isEqualTo(report.presentation());
        assertThat(internal.recoverDiagnosis(SECRET,event)).isEqualTo(report);
        assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=?",Integer.class,owner)).isZero();
    }

    @Test void onlyOneReservationUntilDisconnectedAndKnownUnusedOrCompleted() {
        long owner = studentWithDirection();
        var session = intents.start(owner, intents.issue(owner), "java-backend", "PHONE").id();
        var held = intents.issue(owner);
        assertThatThrownBy(() -> intents.start(owner, held, "java-backend", "PHONE")).isInstanceOf(ResponseStatusException.class);
        var op = UUID.randomUUID();
        sessions.registerDiagnosisOperation(owner, session, op);
        assertThat(sessions.cancelDiagnosisOperation(owner, session, op)).isTrue();
        assertThat(sessions.cancelDiagnosisOperation(owner, session, op)).isTrue();
        assertThat(sessions.get(owner, session).status()).isEqualTo("PAUSED");
        assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE request_id=?",String.class,"realtime:"+session+":0")).isEqualTo("RELEASED");

        var next = intents.start(owner, held, "java-backend", "PHONE").id();
        var op2 = UUID.randomUUID();
        sessions.registerDiagnosisOperation(owner,next,op2);
        sessions.markProviderStarted(owner,next);
        assertThat(sessions.cancelDiagnosisOperation(owner,next,op2)).isTrue();
        assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE request_id=?",String.class,"realtime:"+next+":0")).isEqualTo("ACTIVE");
        var third = intents.issue(owner);
        assertThatThrownBy(() -> intents.start(owner,third,"java-backend","PHONE")).isInstanceOf(ResponseStatusException.class);
    }

    @Autowired LocalDiagnosisProgress progress;
    @Autowired LocalDiagnosisProgressController recoveryController;

    @Test void videoCheckpointRoundTripKeepsOriginalFrameAndRejectsAChangedMode() {
        long owner = studentWithDirection(), other = studentWithDirection();
        var id = intents.start(owner,intents.issue(owner),"java-backend","VIDEO").id();
        var operation = UUID.randomUUID();
        var grant = authorization.issue(owner,id);
        admission.consume(SECRET,grant,new RealtimeGrantAdmissionController.Admission(owner,id,"VIDEO",LocalCallLighting.DARK,LocalCallFraming.TILTED));
        var epoch = sessions.registerDiagnosisOperation(owner,id,operation);
        var first = progress.answer(owner,id,operation,epoch,1);
        sessions.cancelDiagnosisOperation(owner,id,operation);
        var paused = progress.latest(owner,"java-backend",null);
        assertThat(paused).as("paused original video must be discoverable after login").isNotNull();
        assertThat(paused.sessionId()).isEqualTo(id);
        var principal = org.mockito.Mockito.mock(com.fieldward.account.AccountPrincipal.class);
        org.mockito.Mockito.when(principal.accountId()).thenReturn(owner);
        var attempt = intents.issue(owner);
        var wrong = new LocalDiagnosisProgressController.Resume(""+owner,"java-backend","PHONE",id);
        assertThatThrownBy(() -> recoveryController.resume(principal,attempt,wrong)).isInstanceOf(ResponseStatusException.class);
        assertThat(progress.latest(other,"java-backend",null)).isNull();
        assertThat(progress.latest(owner,"java-backend","PHONE")).isNull();
        assertThatThrownBy(() -> intents.resume(other,intents.issue(other),"java-backend","VIDEO",id)).isInstanceOf(ResponseStatusException.class);
        var resume = new LocalDiagnosisProgressController.Resume(""+owner,"java-backend","VIDEO",id);
        assertThat(recoveryController.resume(principal,attempt,resume).id()).isEqualTo(id);
        assertThat(recoveryController.resume(principal,attempt,resume).mode()).isEqualTo("VIDEO");
        var newGrant = authorization.issue(owner,id);
        admission.consume(SECRET,newGrant,new RealtimeGrantAdmissionController.Admission(owner,id,"VIDEO",LocalCallLighting.BRIGHT,LocalCallFraming.FRAMED));
        var second = UUID.randomUUID();
        var newEpoch = sessions.registerDiagnosisOperation(owner,id,second);
        assertThat(newEpoch).isGreaterThan(epoch);
        assertThat(progress.restore(owner,id,second,newEpoch).question()).isEqualTo(first.question());
        assertThatThrownBy(() -> progress.answer(owner,id,operation,epoch,2)).isInstanceOf(ResponseStatusException.class);
        var input = new com.fieldward.mentor.DiagnosisReports.Input("java-backend","测试",java.util.List.of(),"");
        var event = new RealtimeInternalController.RecoverDiagnosis(owner,id,second,"done","report",input,newEpoch);
        var report = internal.recoverDiagnosis(SECRET,event);
        assertThat(report.presentation()).contains("整体偏暗",LocalCallFraming.TILTED.suggestion());
        assertThat(internal.recoverDiagnosis(SECRET,event)).isEqualTo(report);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,owner)).isOne();
    }

    @Test void checkpointsBelongToAnAdmittedPhoneOperationAndResumeOnlyOncePerIntent() {
        long owner = studentWithDirection(), other = studentWithDirection();
        var original = intents.issue(owner);
        var id = intents.start(owner,original,"java-backend","PHONE").id();
        var operation = UUID.randomUUID();
        var epoch = sessions.registerDiagnosisOperation(owner,id,operation);
        var first = progress.answer(owner,id,operation,epoch,1);
        assertThat(first.revision()).isOne();
        assertThat(first.question()).contains("负责");
        assertThat(db.queryForObject("SELECT local_diagnosis_question FROM realtime_sessions WHERE id=?",String.class,id)).isEqualTo(first.question());
        assertThat(progress.answer(owner,id,operation,epoch,1)).isEqualTo(first);
        sessions.cancelDiagnosisOperation(owner,id,operation);
        assertThat(progress.latest(owner,"java-backend",null).sessionId()).isEqualTo(id);
        assertThat(progress.latest(other,"java-backend",null)).isNull();
        assertThat(progress.latest(owner,"software-testing",null)).isNull();
        var attempt = intents.issue(owner);
        assertThatThrownBy(() -> intents.resume(other,intents.issue(other),"java-backend","PHONE",id)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> progress.answer(owner,id,operation,epoch,2)).isInstanceOf(ResponseStatusException.class);
        assertThat(intents.resume(owner,attempt,"java-backend","PHONE",id).id()).isEqualTo(id);
        assertThat(intents.resume(owner,attempt,"java-backend","PHONE",id).id()).isEqualTo(id);
        assertThatThrownBy(() -> intents.resume(owner,intents.issue(owner),"java-backend","PHONE",id)).isInstanceOf(ResponseStatusException.class);
        intents.cancel(owner,original);
        assertThat(sessions.get(owner,id).status()).isEqualTo("ACTIVE");
        assertThat(sessions.registerDiagnosisOperation(owner,id,UUID.randomUUID())).isGreaterThan(epoch);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='ACTIVE'",Integer.class,owner)).isOne();
    }

    @Test void expiredUnusedPhoneOperationCannotWriteIntoItsResumedSegment() {
        long owner = studentWithDirection();
        var id = intents.start(owner,intents.issue(owner),"java-backend","PHONE").id();
        var operation = UUID.randomUUID();
        long epoch = sessions.registerDiagnosisOperation(owner,id,operation);
        progress.answer(owner,id,operation,epoch,1);
        db.update("UPDATE realtime_sessions SET updated_at=now()-interval '31 minutes' WHERE id=?",id);
        sessions.expire();
        intents.resume(owner,intents.issue(owner),"java-backend","PHONE",id);
        assertThatThrownBy(() -> progress.answer(owner,id,operation,epoch,2)).isInstanceOf(ResponseStatusException.class);
        assertThat(sessions.registerDiagnosisOperation(owner,id,UUID.randomUUID())).isGreaterThan(epoch);
    }

    @Test void abandonedExpiredLocalIntentIsReclaimedAfterReloginButKnownOrPossibleCostsStayHeld() {
        long owner = studentWithDirection();
        var first = intents.issue(owner);
        var abandoned = intents.start(owner,first,"java-backend","PHONE").id();
        db.update("UPDATE diagnosis_creation_intents SET expires_at=now()-interval '1 minute' WHERE id=?",first);
        var next = intents.issue(owner);
        var session = intents.start(owner,next,"java-backend","PHONE").id();
        assertThat(sessions.get(owner, abandoned).status()).isEqualTo("PAUSED");
        assertThat(db.queryForObject("SELECT count(*) FROM diagnosis_creation_intents WHERE id=?",Integer.class,first)).isZero();
        var op = UUID.randomUUID();
        sessions.registerDiagnosisOperation(owner,session,op);
        db.update("UPDATE diagnosis_creation_intents SET expires_at=now()-interval '1 minute' WHERE id=?",next);
        var retry = intents.issue(owner);
        assertThatThrownBy(() -> intents.start(owner,retry,"java-backend","PHONE")).isInstanceOf(ResponseStatusException.class);
        sessions.cancelDiagnosisOperation(owner,session,op);
        intents.issue(owner);
        assertThat(db.queryForObject("SELECT count(*) FROM diagnosis_creation_intents WHERE id=?",Integer.class,next)).isZero();
        var unknown = intents.start(owner,retry,"java-backend","PHONE").id();
        sessions.markProviderStarted(owner,unknown);
        db.update("UPDATE diagnosis_creation_intents SET expires_at=now()-interval '1 minute' WHERE id=?",retry);
        var last = intents.issue(owner);
        assertThatThrownBy(() -> intents.start(owner,last,"java-backend","PHONE")).isInstanceOf(ResponseStatusException.class);
    }

    @Test void expiredLegacyIntentIsNeverTreatedAsAnAbandonedSyntheticRun() {
        long owner = studentWithDirection();
        var intent = intents.issue(owner);
        var session = intents.start(owner,intent,"java-backend","PHONE").id();
        db.update("UPDATE diagnosis_creation_intents SET local_synthetic=false,expires_at=now()-interval '1 minute' WHERE id=?",intent);
        var next = intents.issue(owner);
        assertThatThrownBy(() -> intents.start(owner,next,"java-backend","PHONE")).isInstanceOf(ResponseStatusException.class);
        assertThat(sessions.get(owner,session).status()).isEqualTo("ACTIVE");
        assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE request_id=?",String.class,"realtime:"+session+":0")).isEqualTo("ACTIVE");
    }

    @Test void syntheticProfileRejectsExplicitLegacyIntentsAndHistoricalPhoneSessions() {
        long owner = studentWithDirection();
        var account = org.mockito.Mockito.mock(com.fieldward.account.AccountPrincipal.class);
        org.mockito.Mockito.when(account.accountId()).thenReturn(owner);
        var intent = intents.issue(owner);
        db.update("UPDATE diagnosis_creation_intents SET local_synthetic=false WHERE id=?",intent);
        forbidden(() -> intents.start(owner,intent,"java-backend","PHONE"));
        forbidden(() -> intents.cancel(owner,intent));
        var id = sessions.start(owner,"DIAGNOSIS","PHONE",UUID.randomUUID().toString()).id();
        db.update("UPDATE diagnosis_creation_intents SET session_id=?,state='CONSUMED',direction_id='java-backend',mode='PHONE' WHERE id=?",id,intent);
        forbidden(() -> intents.start(owner,intent,"java-backend","PHONE"));
        forbidden(() -> intents.cancel(owner,intent));
        String grant = authorization.issue(owner,id);
        var operation = UUID.randomUUID();
        forbidden(() -> controller.grant(account,id));
        forbidden(() -> admission.consume(SECRET,grant,new RealtimeGrantAdmissionController.Admission(owner,id)));
        forbidden(() -> internal.syntheticTurn(SECRET,grant,new RealtimeInternalController.Heartbeat(owner,id)));
        forbidden(() -> internal.completeDiagnosis(SECRET,grant,new RealtimeInternalController.AtomicDiagnosis(owner,id,"f","r",null,0L)));
        forbidden(() -> internal.recoverDiagnosis(SECRET,new RealtimeInternalController.RecoverDiagnosis(owner,id,operation,"f","r",null,0L)));
        forbidden(() -> internal.cancelDiagnosisOperation(SECRET,new RealtimeInternalController.DiagnosisOperation(owner,id,operation)));
        assertThat(sessions.get(owner,id).status()).isEqualTo("ACTIVE");
    }

    private void forbidden(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode().value()).isEqualTo(403));
    }

    @Test void completedSyntheticReportRemainsRecoverableAfterExpiredCreationIntentIsCleaned() {
        long owner = studentWithDirection();
        var intent = intents.issue(owner);
        var id = intents.start(owner,intent,"java-backend","PHONE").id();
        var operation = UUID.randomUUID();
        var epoch = sessions.registerDiagnosisOperation(owner,id,operation);
        var report = new com.fieldward.mentor.DiagnosisReports.Input("java-backend","synthetic",java.util.List.of(),null);
        var recovery = new RealtimeInternalController.RecoverDiagnosis(owner,id,operation,"finish","event",report,epoch);
        internal.recoverDiagnosis(SECRET,recovery);
        db.update("UPDATE diagnosis_creation_intents SET expires_at=now()-interval '1 minute' WHERE id=?",intent);
        intents.issue(owner);
        assertThat(db.queryForObject("SELECT count(*) FROM diagnosis_creation_intents WHERE id=?",Integer.class,intent)).isZero();
        assertThat(internal.recoverDiagnosis(SECRET,recovery).sessionId()).isEqualTo(id);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,owner)).isOne();
    }

    @Test void clientAbortingBeforeSyntheticCompletionInvalidatesTheOldEpoch() {
        long owner = studentWithDirection();
        var intent = intents.issue(owner);
        var session = intents.start(owner,intent,"java-backend","PHONE").id();
        long epoch = sessions.registerDiagnosisOperation(owner,session,UUID.randomUUID());
        intents.cancel(owner,intent);
        assertThatThrownBy(() -> sessions.finishDiagnosisAtEpoch(owner,session,"late-finish",epoch)).isInstanceOf(ResponseStatusException.class);
    }
}
