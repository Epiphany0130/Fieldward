package com.fieldward.mentor;
import com.fieldward.PostgresIntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChallengeReassessmentIntegrationTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate db; @Autowired CapabilityChallenges challenges; @Autowired ChallengeReassessment service;
    @Autowired tools.jackson.databind.json.JsonMapper json;
    @org.springframework.test.context.bean.override.mockito.MockitoBean MentorModel model;
    @Test @Transactional void revisionIsOwnedIdempotentEvidenceBoundAndPreservesOriginal() throws Exception {
        long account=account(), other=account();
        db.update("UPDATE credit_accounts SET balance=1000 WHERE account_id=?",account);
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')",account);
        long report=db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt,report) VALUES (?,1,'java-backend',?,'READY',1,CAST(? AS jsonb)) RETURNING id",Long.class,account,"c".repeat(64),"{\"summary\":\"SQL 能力不足\"}");
        var challenge=challenges.createReport(account,"revision",report,"SQL 能力不足","有异议");
        challenges.selectCapability(account,challenge.id(),"sql");
        long v=db.queryForObject("INSERT INTO learning_verifications(account_id,capability_id,request_id,created_at) VALUES (?,'sql','verify',clock_timestamp()) RETURNING id",Long.class,account);
        challenges.bindVerification(account,challenge.id(),v);
        long e=db.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING',?,'PASSED') RETURNING id",Long.class,account,Long.toString(v));
        db.update("UPDATE learning_verifications SET question='q',answer='a',outcome='PASSED',feedback='通过',evidence_id=? WHERE id=?",e,v);
        challenges.resolve(account,challenge.id(),e);
        when(model.available()).thenReturn(true);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenAnswer(inv -> { assertThat(inv.getArgument(1).toString()).contains("question=q", "answer=a"); return json.readTree("{\"relation\":\"CONFLICTS\",\"evidenceId\":"+e+"}"); });
        assertThatThrownBy(() -> service.revise(other,challenge.id())).isInstanceOf(ResponseStatusException.class);
        var result=service.revise(account,challenge.id());
        assertThat(result.relation()).isEqualTo("CONFLICTS"); assertThat(result.outcome()).isEqualTo("PASSED");
        assertThat(challenges.list(account)).filteredOn(c -> c.id() == challenge.id()).singleElement().extracting(CapabilityChallenges.Challenge::reassessedAt).isNotNull();
        assertThat(service.revise(account,challenge.id())).isEqualTo(result);
        verify(model,times(1)).completeJson(anyString(),any(),anyInt(),any(),any());
        assertThat(service.get(other,challenge.id())).isNull();
        assertThat(db.queryForObject("SELECT report->>'summary' FROM career_assessments WHERE id=?",String.class,report)).isEqualTo("SQL 能力不足");
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,account)).isEqualTo(1);
        var second=challenges.createReport(account,"invalid",report,"SQL 能力不足","另一处有异议");
        challenges.selectCapability(account,second.id(),"sql");
        long v2=db.queryForObject("INSERT INTO learning_verifications(account_id,capability_id,request_id,created_at) VALUES (?,'sql','verify2',clock_timestamp()) RETURNING id",Long.class,account);
        challenges.bindVerification(account,second.id(),v2);
        long e2=db.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING',?,'NEEDS_PRACTICE') RETURNING id",Long.class,account,Long.toString(v2));
        db.update("UPDATE learning_verifications SET question='q2',answer='a',outcome='NEEDS_PRACTICE',feedback='练习',evidence_id=? WHERE id=?",e2,v2);
        challenges.resolve(account,second.id(),e2);
        doReturn(json.readTree("{\"relation\":\"CONFLICTS\",\"evidenceId\":"+e+"}")).when(model).completeJson(anyString(),any(),anyInt(),any(),any());
        assertThatThrownBy(() -> service.revise(account,second.id())).isInstanceOf(ResponseStatusException.class);
        assertThat(service.get(account,second.id())).isNull();
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='ACTIVE'",Integer.class,account)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,account)).isEqualTo(1);

    }
    @Test void concurrentRequestsRunOneModelCallAndSettleOnce() throws Exception {
        long account=account(); db.update("UPDATE credit_accounts SET balance=1000 WHERE account_id=?",account);
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')",account);
        long report=db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt,report) VALUES (?,1,'java-backend',?,'READY',1,CAST(? AS jsonb)) RETURNING id",Long.class,account,"d".repeat(64),"{\"summary\":\"SQL 索引不会\"}");
        var challenge=challenges.createReport(account,"concurrent",report,"SQL 索引不会","有异议"); challenges.selectCapability(account,challenge.id(),"sql");
        long v=db.queryForObject("INSERT INTO learning_verifications(account_id,capability_id,request_id,created_at) VALUES (?,'sql','concurrent',clock_timestamp()) RETURNING id",Long.class,account);
        challenges.bindVerification(account,challenge.id(),v);
        long e=db.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING',?,'PASSED') RETURNING id",Long.class,account,Long.toString(v));
        db.update("UPDATE learning_verifications SET question='q',answer='a',outcome='PASSED',feedback='通过',evidence_id=? WHERE id=?",e,v); challenges.resolve(account,challenge.id(),e);
        var entered=new java.util.concurrent.CountDownLatch(1); var release=new java.util.concurrent.CountDownLatch(1);
        when(model.available()).thenReturn(true);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenAnswer(inv -> { entered.countDown(); if(!release.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("timeout"); return json.readTree("{\"relation\":\"CONFLICTS\",\"evidenceId\":"+e+"}"); });
        var executor=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first=executor.submit(() -> service.revise(account,challenge.id()));
            assertThat(entered.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var second=executor.submit(() -> service.revise(account,challenge.id()));
            assertThatThrownBy(() -> second.get(5,java.util.concurrent.TimeUnit.SECONDS)).hasCauseInstanceOf(ResponseStatusException.class);
            release.countDown(); assertThat(first.get(5,java.util.concurrent.TimeUnit.SECONDS).relation()).isEqualTo("CONFLICTS");
            assertThat(service.revise(account,challenge.id()).evidenceId()).isEqualTo(e);
            verify(model,times(1)).completeJson(anyString(),any(),anyInt(),any(),any());
            assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,account)).isEqualTo(1);
        } finally { release.countDown(); executor.shutdownNow(); }
    }
    private long account() { return db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?, 'test','x','STUDENT') RETURNING id",Long.class,UUID.randomUUID()+"@test.invalid"); }
}
