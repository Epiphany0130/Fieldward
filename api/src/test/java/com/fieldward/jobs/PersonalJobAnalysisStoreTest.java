package com.fieldward.jobs;

import com.fieldward.credits.CreditService;
import com.fieldward.mentor.MentorModel;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PersonalJobAnalysisStoreTest extends JobAnalysisIntegrationTest {
    @Autowired PersonalJobAnalysisService configuredService; @Autowired JdbcTemplate db; @Autowired CreditService credits; @Autowired com.fieldward.mentor.CapabilityService capabilities; @Autowired PersonalAnalysisCleanup cleanup; @Autowired TransactionTemplate tx; @Autowired JsonMapper json;
    @Test void evidenceIsRestrictedToItsOwner() {
        long a=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES ('analysis-owner@test','x','x','STUDENT') RETURNING id",Long.class);
        long b=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES ('analysis-other@test','x','x','STUDENT') RETURNING id",Long.class);
        long id=db.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING','lesson','PASSED') RETURNING id",Long.class,a);
        var model=mock(MentorModel.class);
        var service=new PersonalJobAnalysisService(db,json,model,credits,tx,List.of(),10,true);
        assertThat(service.evidence(a,id).id()).isEqualTo(id);
        assertThatThrownBy(() -> service.evidence(b,id)).hasMessageContaining("证据不存在");
        verifyNoInteractions(model);
    }
    @Test void automaticAnalysisCachesSnapshotAndChargesOnlyOnce() throws Exception {
        String unique=java.util.UUID.randomUUID().toString();
        long account=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+"@test");
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','熟悉 SQL；项目经验','https://example.com/job') RETURNING id",Long.class,job);
        var session=java.util.UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status,local_synthetic,local_diagnosis_lighting) VALUES (?,? ,?,'DIAGNOSIS','VIDEO','COMPLETED',true,'EVEN')",session,account,unique);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'x','{}','{}')",session,account);
        long evidence=db.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING','lesson','PASSED') RETURNING id",Long.class,account);
        // A later self-assessment does not supersede an earlier verified outcome.
        db.update("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','SELF_REPORT','self','PENDING')",account);
        db.update("INSERT INTO resume_versions(account_id,version,content) VALUES (?,1,CAST(? AS jsonb))",account,"{\"text\":\"隐私项目描述\"}");
        var source=mock(JobSource.class); when(source.id()).thenReturn(unique); when(source.authorized()).thenReturn(true); when(source.allowedHosts()).thenReturn(java.util.Set.of("example.com"));
        var model=mock(MentorModel.class); when(model.available()).thenReturn(true);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenReturn(json.readTree("{\"clauses\":[{\"text\":\"熟悉 SQL\",\"kind\":\"TECHNICAL\"},{\"text\":\"项目经验\",\"kind\":\"PROJECT\"}],\"percent\":100,\"findings\":[{\"requirement\":\"熟悉 SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":["+evidence+"],\"resumeQuote\":\"\"},{\"requirement\":\"项目经验\",\"status\":\"SELF_REPORTED\",\"evidenceIds\":[],\"resumeQuote\":\"隐私项目描述\"}]}"));
        var service=new PersonalJobAnalysisService(db,json,model,credits,tx,List.of(source),10,true);
        assertThat(service.cached(account,version)).isNull();
        var first=service.analyze(account,version);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND stage='JOB_ANALYSIS' AND status='SETTLED'",Integer.class,account)).isOne();
        assertThat(service.cached(account,List.of(version)).get(version).percent()).isEqualTo(50);
        assertThat(service.cached(account,version).findings().get(1).resumeQuote()).isEqualTo("隐私项目描述");
        db.update("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','SELF_REPORT','newer','PENDING')",account);
        var cached=service.analyze(account,version);
        assertThat(first.percent()).isEqualTo(50);
        assertThat(cached.percent()).isEqualTo(50);
        assertThat(service.cached(account,version).percent()).isEqualTo(50);
        for (var framing : com.fieldward.realtime.LocalCallFraming.values()) {
            db.update("UPDATE realtime_sessions SET local_video_framing=? WHERE id=?",framing.name(),session);
            db.update("UPDATE diagnosis_reports SET report=jsonb_build_object('presentation',?::text) WHERE session_id=?",framing.suggestion(),session);
            // The marketplace reads this cache using the current job, resume and evidence digest.
            assertThat(service.cached(account,List.of(version)).get(version)).isEqualTo(first);
        }
        db.update("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING','fresh','NEEDS_PRACTICE')",account);
        assertThat(service.cached(account,List.of(version))).isEmpty();
        assertThat(cached.findings().get(1).resumeQuote()).isEqualTo("隐私项目描述");
        assertThat(db.queryForObject("SELECT result::text FROM personal_job_analyses WHERE account_id=?",String.class,account)).doesNotContain("隐私项目描述");
        var context = org.mockito.ArgumentCaptor.forClass(MentorModel.UsageContext.class);
        var prompt = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(model,times(1)).completeJson(prompt.capture(),any(),anyInt(),any(),context.capture());
        assertThat(prompt.getValue()).contains("不要把标点或换行单独列入 clauses", "整个片段标为 UNKNOWN");
        assertThat(context.getValue().accountId()).isEqualTo(account);
        assertThat(context.getValue().operation()).isEqualTo("personal_job_analysis");
        assertThat(context.getValue().reservationId()).isEqualTo(db.queryForObject("SELECT request_id FROM credit_reservations WHERE account_id=? AND status='SETTLED'", String.class, account));
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='SETTLED'",Integer.class,account)).isEqualTo(1);
    }

    @Test void priorAlgorithmResultIsRecomputedWithoutAnotherCharge() throws Exception {
        String unique=java.util.UUID.randomUUID().toString();
        long account=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+"@test");
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','熟悉 SQL','https://example.com/job') RETURNING id",Long.class,job);
        var session=java.util.UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','COMPLETED')",session,account,unique);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'x','{}','{}')",session,account);
        long evidence=db.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING','lesson','PASSED') RETURNING id",Long.class,account);
        db.update("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','SELF_REPORT','self','PENDING')",account);
        var source=mock(JobSource.class); when(source.id()).thenReturn(unique); when(source.authorized()).thenReturn(true); when(source.allowedHosts()).thenReturn(java.util.Set.of("example.com"));
        var model=mock(MentorModel.class); when(model.available()).thenReturn(true);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenReturn(json.readTree("{\"clauses\":[{\"text\":\"熟悉 SQL\",\"kind\":\"TECHNICAL\"}],\"percent\":100,\"findings\":[{\"requirement\":\"熟悉 SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":["+evidence+"],\"resumeQuote\":\"\"}]}"));
        var service=new PersonalJobAnalysisService(db,json,model,credits,tx,List.of(source),10,true);
        assertThat(service.analyze(account,version).percent()).isEqualTo(100);
        var raw = db.query("SELECT id,capability_id,source_type,source_id,outcome FROM capability_evidence WHERE account_id=? ORDER BY id", (r,n) -> new PersonalJobAnalysisService.Evidence(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5)), account);
        var legacyDigest=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(raw)));
        db.update("UPDATE personal_job_analyses SET algorithm_version=5,evidence_version=? WHERE account_id=?",legacyDigest,account);
        assertThat(service.analyze(account,version).percent()).isEqualTo(100);
        verify(model,times(2)).completeJson(anyString(),any(),anyInt(),any(),any());
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='SETTLED'",Integer.class,account)).isEqualTo(1);
    }

    @Test void legacyCacheWithNewShadowedSelfReportRecomputesOnceWithoutCharge() throws Exception {
        String unique=java.util.UUID.randomUUID().toString();
        long account=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+"@test");
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','熟悉 SQL','https://example.com/job') RETURNING id",Long.class,job);
        var session=java.util.UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','COMPLETED')",session,account,unique);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'x','{}','{}')",session,account);
        long evidence=db.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING','lesson','PASSED') RETURNING id",Long.class,account);
        db.update("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','SELF_REPORT','self','PENDING')",account);
        var source=mock(JobSource.class); when(source.id()).thenReturn(unique); when(source.authorized()).thenReturn(true); when(source.allowedHosts()).thenReturn(java.util.Set.of("example.com"));
        var model=mock(MentorModel.class); when(model.available()).thenReturn(true);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenReturn(json.readTree("{\"clauses\":[{\"text\":\"熟悉 SQL\",\"kind\":\"TECHNICAL\"}],\"percent\":100,\"findings\":[{\"requirement\":\"熟悉 SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":["+evidence+"],\"resumeQuote\":\"\"}]}"));
        var service=new PersonalJobAnalysisService(db,json,model,credits,tx,List.of(source),10,true);
        assertThat(service.analyze(account,version).percent()).isEqualTo(100);
        var raw = db.query("SELECT id,capability_id,source_type,source_id,outcome FROM capability_evidence WHERE account_id=? ORDER BY id", (r,n) -> new PersonalJobAnalysisService.Evidence(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5)), account);
        var legacyDigest=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(raw)));
        db.update("UPDATE personal_job_analyses SET algorithm_version=5,evidence_version=? WHERE account_id=?",legacyDigest,account);
        db.update("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','SELF_REPORT','newer','PENDING')",account);
        assertThat(service.analyze(account,version).percent()).isEqualTo(100);
        verify(model,times(2)).completeJson(anyString(),any(),anyInt(),any(),any());
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='SETTLED'",Integer.class,account)).isEqualTo(1);
        // A genuine later assessment requires new analysis and does not reuse the one-time allowance.
        db.update("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING','reassessment','NEEDS_PRACTICE')",account);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenReturn(json.readTree("{\"clauses\":[{\"text\":\"熟悉 SQL\",\"kind\":\"TECHNICAL\"}],\"percent\":0,\"findings\":[{\"requirement\":\"熟悉 SQL\",\"status\":\"PENDING\",\"evidenceIds\":[],\"resumeQuote\":\"\"}]}"));
        assertThat(service.analyze(account,version).percent()).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='SETTLED'",Integer.class,account)).isEqualTo(2);
    }

    @Test void legacyFallbackRemainsFreeAfterModelFailureAndRetry() throws Exception {
        String unique=java.util.UUID.randomUUID().toString();
        long account=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+"@test");
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','熟悉 SQL','https://example.com/job') RETURNING id",Long.class,job);
        var session=java.util.UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','COMPLETED')",session,account,unique);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'x','{}','{}')",session,account);
        long evidence=db.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING','lesson','PASSED') RETURNING id",Long.class,account);
        db.update("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','SELF_REPORT','self','PENDING')",account);
        var source=mock(JobSource.class); when(source.id()).thenReturn(unique); when(source.authorized()).thenReturn(true); when(source.allowedHosts()).thenReturn(java.util.Set.of("example.com"));
        var model=mock(MentorModel.class); when(model.available()).thenReturn(true);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenReturn(json.readTree("{\"clauses\":[{\"text\":\"熟悉 SQL\",\"kind\":\"TECHNICAL\"}],\"percent\":100,\"findings\":[{\"requirement\":\"熟悉 SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":["+evidence+"],\"resumeQuote\":\"\"}]}"));
        var service=new PersonalJobAnalysisService(db,json,model,credits,tx,List.of(source),10,true);
        assertThat(service.analyze(account,version).percent()).isEqualTo(100);
        var raw = db.query("SELECT id,capability_id,source_type,source_id,outcome FROM capability_evidence WHERE account_id=? ORDER BY id", (r,n) -> new PersonalJobAnalysisService.Evidence(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5)), account);
        var legacyDigest=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(raw)));
        db.update("UPDATE personal_job_analyses SET algorithm_version=5,evidence_version=? WHERE account_id=?",legacyDigest,account);
        db.update("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','SELF_REPORT','newer','PENDING')",account);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenThrow(new java.io.IOException("temporary"));
        assertThatThrownBy(() -> service.analyze(account,version)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='SETTLED'",Integer.class,account)).isEqualTo(1);
        db.update("UPDATE personal_job_analyses SET updated_at=now()-interval '1 hour' WHERE account_id=? AND status='FAILED'",account);
        doReturn(json.readTree("{\"clauses\":[{\"text\":\"熟悉 SQL\",\"kind\":\"TECHNICAL\"}],\"percent\":100,\"findings\":[{\"requirement\":\"熟悉 SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":["+evidence+"],\"resumeQuote\":\"\"}]}")).when(model).completeJson(anyString(),any(),anyInt(),any(),any());
        assertThat(service.analyze(account,version).percent()).isEqualTo(100);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='SETTLED'",Integer.class,account)).isEqualTo(1);
        verify(model,times(3)).completeJson(anyString(),any(),anyInt(),any(),any());
    }

    @Test void descriptiveClausesDoNotReduceScoreAndRemainExcludedOnCacheRead() throws Exception {
        String unique=java.util.UUID.randomUUID().toString();
        long account=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+"@test");
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','职位职责；SQL；团队介绍','https://example.com/job') RETURNING id",Long.class,job);
        var session=java.util.UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','COMPLETED')",session,account,unique);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'x','{}','{}')",session,account);
        long evidence=db.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING','lesson','PASSED') RETURNING id",Long.class,account);
        var source=mock(JobSource.class); when(source.id()).thenReturn(unique); when(source.authorized()).thenReturn(true); when(source.allowedHosts()).thenReturn(java.util.Set.of("example.com"));
        var model=mock(MentorModel.class); when(model.available()).thenReturn(true);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenReturn(json.readTree("{\"clauses\":[{\"text\":\"职位职责\",\"kind\":\"OTHER\"},{\"text\":\"SQL\",\"kind\":\"TECHNICAL\"},{\"text\":\"团队介绍\",\"kind\":\"OTHER\"}],\"percent\":100,\"findings\":[{\"requirement\":\"SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":["+evidence+"],\"resumeQuote\":\"\"}]}"));
        var service=new PersonalJobAnalysisService(db,json,model,credits,tx,List.of(source),10,true);
        assertThat(service.analyze(account,version).percent()).isEqualTo(100);
        assertThat(service.analyze(account,version).percent()).isEqualTo(100);
        verify(model,times(1)).completeJson(anyString(),any(),anyInt(),any(),any());
    }

    @Test void incompleteClassificationReleasesCreditAndCachedReadStaysUnscored() throws Exception {
        String unique=java.util.UUID.randomUUID().toString();
        long account=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+"@test");
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','SQL','https://example.com/job') RETURNING id",Long.class,job);
        var session=java.util.UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','COMPLETED')",session,account,unique);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'x','{}','{}')",session,account);
        long evidence=db.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING','lesson','PASSED') RETURNING id",Long.class,account);
        var source=mock(JobSource.class); when(source.id()).thenReturn(unique); when(source.authorized()).thenReturn(true); when(source.allowedHosts()).thenReturn(java.util.Set.of("example.com"));
        var model=mock(MentorModel.class); when(model.available()).thenReturn(true);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenReturn(json.readTree("{\"percent\":100,\"findings\":[{\"requirement\":\"SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":["+evidence+"],\"resumeQuote\":\"\"}]}"));
        var service=new PersonalJobAnalysisService(db,json,model,credits,tx,List.of(source),10,true);
        assertThat(service.analyze(account,version).percent()).isNull();
        assertThat(service.analyze(account,version).percent()).isNull();
        verify(model,times(1)).completeJson(anyString(),any(),anyInt(),any(),any());
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='SETTLED'",Integer.class,account)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='RELEASED'",Integer.class,account)).isEqualTo(1);
    }

    @Test void mixedNegationCannotScoreOrChargeAndCacheRemainsUnknown() throws Exception {
        String unique=java.util.UUID.randomUUID().toString();
        long account=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+"@test");
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','SQL；无需经验但要求 Python','https://example.com/job') RETURNING id",Long.class,job);
        var session=java.util.UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','COMPLETED')",session,account,unique);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'x','{}','{}')",session,account);
        long evidence=db.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING','lesson','PASSED') RETURNING id",Long.class,account);
        var source=mock(JobSource.class); when(source.id()).thenReturn(unique); when(source.authorized()).thenReturn(true); when(source.allowedHosts()).thenReturn(java.util.Set.of("example.com"));
        var model=mock(MentorModel.class); when(model.available()).thenReturn(true);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenReturn(json.readTree("{\"clauses\":[{\"text\":\"SQL\",\"kind\":\"TECHNICAL\"},{\"text\":\"无需经验但要求 Python\",\"kind\":\"CONDITION\"}],\"percent\":100,\"findings\":[{\"requirement\":\"SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":["+evidence+"],\"resumeQuote\":\"\"}]}"));
        var service=new PersonalJobAnalysisService(db,json,model,credits,tx,List.of(source),10,true);
        assertThat(service.analyze(account,version).percent()).isNull();
        assertThat(service.analyze(account,version).percent()).isNull();
        verify(model,times(1)).completeJson(anyString(),any(),anyInt(),any(),any());
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='SETTLED'",Integer.class,account)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='RELEASED'",Integer.class,account)).isEqualTo(1);
    }

    @Test void zeroScoreCitesLatestNeedsPracticeEvidenceAndRemainsPrivate() throws Exception {
        String unique=java.util.UUID.randomUUID().toString();
        long account=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+"@test");
        long other=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+"other@test");
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','SQL','https://example.com/job') RETURNING id",Long.class,job);
        var session=java.util.UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,? ,?,'DIAGNOSIS','PHONE','COMPLETED')",session,account,unique);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'x','{}','{}')",session,account);
        long old=db.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','DIAGNOSIS','old','PASSED') RETURNING id",Long.class,account);
        long latest=db.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','DIAGNOSIS','new','NEEDS_PRACTICE') RETURNING id",Long.class,account);
        var source=mock(JobSource.class); when(source.id()).thenReturn(unique); when(source.authorized()).thenReturn(true); when(source.allowedHosts()).thenReturn(java.util.Set.of("example.com"));
        var model=mock(MentorModel.class); when(model.available()).thenReturn(true);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenReturn(json.readTree("{\"clauses\":[{\"text\":\"SQL\",\"kind\":\"TECHNICAL\"}],\"percent\":0,\"findings\":[{\"requirement\":\"SQL\",\"status\":\"PENDING\",\"evidenceIds\":[],\"resumeQuote\":\"\"}]}"));
        var service=new PersonalJobAnalysisService(db,json,model,credits,tx,List.of(source),10,true);
        var result=service.analyze(account,version);
        assertThat(result.percent()).isZero();
        assertThat(result.findings().getFirst().evidenceIds()).containsExactly(latest).doesNotContain(old);
        assertThat(service.analyze(account,version).findings().getFirst().evidenceIds()).containsExactly(latest);
        assertThat(service.evidence(account,latest).outcome()).isEqualTo("NEEDS_PRACTICE");
        assertThatThrownBy(() -> service.evidence(other,latest)).hasMessageContaining("证据不存在");
    }

    @Test void expiredPersonalAnalysisReleasesReservedCreditsWithoutAccountActivity() {
        String unique=java.util.UUID.randomUUID().toString();
        long account=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+"@test");
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','SQL','https://example.com/job') RETURNING id",Long.class,job);
        var token=java.util.UUID.randomUUID();
        credits.reserveAi(account,"job-analysis:"+token,"FREE");
        db.update("INSERT INTO personal_job_analyses(account_id,job_version_id,evidence_version,status,claim_id,lease_until) VALUES (?,?,'x','PROCESSING',?,now()-interval '1 second')",account,version,token);
        cleanup.recoverExpired();
        assertThat(db.queryForObject("SELECT status FROM personal_job_analyses WHERE account_id=?",String.class,account)).isEqualTo("FAILED");
        assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE request_id=?",String.class,"job-analysis:"+token)).isEqualTo("RELEASED");
    }

    @Test void concurrentAccountsCannotExceedGlobalDailyBudget() throws Exception {
        String unique=java.util.UUID.randomUUID().toString();
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','SQL','https://example.com/job') RETURNING id",Long.class,job);
        long[] accounts=new long[2];
        for (int i=0;i<2;i++) {
            accounts[i]=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+i+"@test");
            var session=java.util.UUID.randomUUID();
            db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,? ,?,'DIAGNOSIS','PHONE','COMPLETED')",session,accounts[i],unique+i);
            db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'x','{}','{}')",session,accounts[i]);
        }
        var source=mock(JobSource.class); when(source.id()).thenReturn(unique); when(source.authorized()).thenReturn(true); when(source.allowedHosts()).thenReturn(java.util.Set.of("example.com"));
        var model=mock(MentorModel.class); when(model.available()).thenReturn(true);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenReturn(json.readTree("{\"clauses\":[{\"text\":\"SQL\",\"kind\":\"TECHNICAL\"}],\"percent\":0,\"findings\":[{\"requirement\":\"SQL\",\"status\":\"PENDING\",\"evidenceIds\":[],\"resumeQuote\":\"\"}]}"));
        var service=new PersonalJobAnalysisService(db,json,model,credits,tx,List.of(source),10,true);
        int count=db.queryForObject("SELECT count(*) FROM personal_job_analysis_attempts WHERE created_at>=now()-interval '24 hours'",Integer.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"globalDailyLimit",count+1);
        var start=new java.util.concurrent.CountDownLatch(1);
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var tasks=java.util.Arrays.stream(accounts).mapToObj(account -> pool.submit(() -> { start.await(); try { service.analyze(account,version); return true; } catch (org.springframework.web.server.ResponseStatusException e) { return false; } })).toList();
            start.countDown();
            assertThat(tasks.stream().map(f -> { try { return f.get(10,java.util.concurrent.TimeUnit.SECONDS); } catch (Exception e) { throw new RuntimeException(e); } }).filter(Boolean::booleanValue).count()).isEqualTo(1);
            verify(model,times(1)).completeJson(anyString(),any(),anyInt(),any(),any());
        } finally { pool.shutdownNow(); }
    }

    @Test void scanCursorSurvivesWorkerReplacementAndRotatesAccounts() {
        String unique=java.util.UUID.randomUUID().toString();
        long[] accounts=new long[2];
        for (int i=0;i<2;i++) {
            accounts[i]=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+i+"@test");
            var session=java.util.UUID.randomUUID();
            db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,? ,?,'DIAGNOSIS','PHONE','COMPLETED')",session,accounts[i],unique+i);
            db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'x','{}','{}')",session,accounts[i]);
        }
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','SQL','https://example.com/job') RETURNING id",Long.class,job);
        db.update("UPDATE personal_analysis_scan_cursor SET last_account=? WHERE id=true",accounts[0]-1);
        var model=mock(MentorModel.class); var service=mock(PersonalJobAnalysisService.class);
        var worker=new PersonalJobAnalysisWorker(db,service,model,tx,true);
        long[] first=tx.execute(status -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(worker,"next"));
        var replacement=new PersonalJobAnalysisWorker(db,service,model,tx,true);
        long[] second=tx.execute(status -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(replacement,"next"));
        assertThat(first[0]).isEqualTo(accounts[0]);
        assertThat(second[0]).isEqualTo(accounts[1]);
    }

    @Test void concurrentCleanupAndPersonalRecoveryFinishWithoutDeadlock() throws Exception {
        String unique=java.util.UUID.randomUUID().toString();
        long account=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+"@test");
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','SQL','https://example.com/job') RETURNING id",Long.class,job);
        var session=java.util.UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,? ,?,'DIAGNOSIS','PHONE','COMPLETED')",session,account,unique);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'x','{}','{}')",session,account);
        var old=java.util.UUID.randomUUID(); credits.reserveAi(account,"job-analysis:"+old,"FREE");
        db.update("INSERT INTO personal_job_analyses(account_id,job_version_id,evidence_version,status,claim_id,lease_until) VALUES (?,?,'old','PROCESSING',?,now()-interval '1 second')",account,version,old);
        var source=mock(JobSource.class); when(source.id()).thenReturn(unique); when(source.authorized()).thenReturn(true); when(source.allowedHosts()).thenReturn(java.util.Set.of("example.com"));
        var model=mock(MentorModel.class); when(model.available()).thenReturn(true);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenReturn(json.readTree("{\"clauses\":[{\"text\":\"SQL\",\"kind\":\"TECHNICAL\"}],\"percent\":0,\"findings\":[{\"requirement\":\"SQL\",\"status\":\"PENDING\",\"evidenceIds\":[],\"resumeQuote\":\"\"}]}"));
        var service=new PersonalJobAnalysisService(db,json,model,credits,tx,List.of(source),10,true);
        var start=new java.util.concurrent.CountDownLatch(1); var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var a=pool.submit(() -> { start.await(); cleanup.recoverExpired(); return true; });
            var b=pool.submit(() -> { start.await(); service.analyze(account,version); return true; });
            start.countDown();
            assertThat(a.get(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(b.get(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE request_id=?",String.class,"job-analysis:"+old)).isEqualTo("RELEASED");
        } finally { pool.shutdownNow(); }
    }

    @Test void scheduledScanDoesNotBlockSchedulerOrEnqueueOverlappingBatches() throws Exception {
        String unique=java.util.UUID.randomUUID().toString();
        long account=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+"@test");
        var session=java.util.UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,? ,?,'DIAGNOSIS','PHONE','COMPLETED')",session,account,unique);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'x','{}','{}')",session,account);
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','SQL','https://example.com/job') RETURNING id",Long.class,job);
        var model=mock(MentorModel.class); when(model.available()).thenReturn(true);
        var service=mock(PersonalJobAnalysisService.class);
        var entered=new java.util.concurrent.CountDownLatch(1); var release=new java.util.concurrent.CountDownLatch(1);
        when(service.analyze(anyLong(),anyLong())).thenAnswer(inv -> { entered.countDown(); release.await(); return null; });
        var worker=new PersonalJobAnalysisWorker(db,service,model,tx,true);
        try {
            worker.process();
            assertThat(entered.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            worker.process();
            verify(service,times(1)).analyze(anyLong(),anyLong());
        } finally { release.countDown(); worker.destroy(); }
    }

    @Test void analysisAndLearningEvidenceUseCompatibleCreditAndAccountLockOrder() throws Exception {
        String unique=java.util.UUID.randomUUID().toString();
        long account=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+"@test");
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','SQL','https://example.com/job') RETURNING id",Long.class,job);
        var session=java.util.UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,? ,?,'DIAGNOSIS','PHONE','COMPLETED')",session,account,unique);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'x','{}','{}')",session,account);
        var source=mock(JobSource.class); when(source.id()).thenReturn(unique); when(source.authorized()).thenReturn(true); when(source.allowedHosts()).thenReturn(java.util.Set.of("example.com"));
        var model=mock(MentorModel.class); when(model.available()).thenReturn(true);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenReturn(json.readTree("{\"clauses\":[{\"text\":\"SQL\",\"kind\":\"TECHNICAL\"}],\"percent\":0,\"findings\":[{\"requirement\":\"SQL\",\"status\":\"PENDING\",\"evidenceIds\":[],\"resumeQuote\":\"\"}]}"));
        var service=new PersonalJobAnalysisService(db,json,model,credits,tx,List.of(source),10,true);
        var locked=new java.util.concurrent.CountDownLatch(1); var resume=new java.util.concurrent.CountDownLatch(1);
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var learning=pool.submit(() -> tx.executeWithoutResult(status -> {
                db.queryForObject("SELECT balance FROM credit_accounts WHERE account_id=? FOR UPDATE",Long.class,account);
                locked.countDown();
                try { if (!resume.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("timeout"); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                db.update("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING','lesson','PASSED')",account);
            }));
            assertThat(locked.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var analysis=pool.submit(() -> service.analyze(account,version));
            resume.countDown();
            learning.get(10,java.util.concurrent.TimeUnit.SECONDS);
            assertThat(analysis.get(10,java.util.concurrent.TimeUnit.SECONDS)).isNotNull();
        } finally { resume.countDown(); pool.shutdownNow(); }
    }

    @Test void diagnosisAccountLockAndLearningEvidenceInsertDoNotDeadlock() throws Exception {
        String unique=java.util.UUID.randomUUID().toString();
        long account=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+"@test");
        var diagnosisLocked=new java.util.concurrent.CountDownLatch(1); var creditLocked=new java.util.concurrent.CountDownLatch(1);
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var diagnosis=pool.submit(() -> tx.executeWithoutResult(status -> {
                db.queryForObject("SELECT id FROM accounts WHERE id=? FOR NO KEY UPDATE",Long.class,account);
                diagnosisLocked.countDown();
                try { if (!creditLocked.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("timeout"); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                db.queryForObject("SELECT balance FROM credit_accounts WHERE account_id=? FOR UPDATE",Long.class,account);
            }));
            var learning=pool.submit(() -> tx.executeWithoutResult(status -> {
                db.queryForObject("SELECT balance FROM credit_accounts WHERE account_id=? FOR UPDATE",Long.class,account);
                creditLocked.countDown();
                try { if (!diagnosisLocked.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("timeout"); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                db.update("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING','lesson','PASSED')",account);
            }));
            diagnosis.get(10,java.util.concurrent.TimeUnit.SECONDS); learning.get(10,java.util.concurrent.TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
    }

    @Test void cleanupDoesNotReleaseLiveAnalysis() {
        String unique=java.util.UUID.randomUUID().toString();
        long account=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+"@test");
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','SQL','https://example.com/job') RETURNING id",Long.class,job);
        var token=java.util.UUID.randomUUID(); credits.reserveAi(account,"job-analysis:"+token,"FREE");
        db.update("INSERT INTO personal_job_analyses(account_id,job_version_id,evidence_version,status,claim_id,lease_until) VALUES (?,?,'x','PROCESSING',?,now()+interval '1 minute')",account,version,token);
        cleanup.recoverExpired();
        assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE request_id=?",String.class,"job-analysis:"+token)).isEqualTo("ACTIVE");
        assertThat(db.queryForObject("SELECT status FROM personal_job_analyses WHERE account_id=?",String.class,account)).isEqualTo("PROCESSING");
    }

    @Test void evidenceChangeBeforeSettlementCannotChargeForStaleInput() throws Exception {
        String unique=java.util.UUID.randomUUID().toString();
        long account=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+"@test");
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','SQL','https://example.com/job') RETURNING id",Long.class,job);
        var session=java.util.UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,? ,?,'DIAGNOSIS','PHONE','COMPLETED')",session,account,unique);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'x','{}','{}')",session,account);
        long evidence=db.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING','old','PASSED') RETURNING id",Long.class,account);
        var source=mock(JobSource.class); when(source.id()).thenReturn(unique); when(source.authorized()).thenReturn(true); when(source.allowedHosts()).thenReturn(java.util.Set.of("example.com"));
        var model=mock(MentorModel.class); when(model.available()).thenReturn(true);
        var generating=new java.util.concurrent.CountDownLatch(1); var continueModel=new java.util.concurrent.CountDownLatch(1);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenAnswer(inv -> { generating.countDown(); if (!continueModel.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("timeout"); return json.readTree("{\"clauses\":[{\"text\":\"SQL\",\"kind\":\"TECHNICAL\"}],\"percent\":100,\"findings\":[{\"requirement\":\"SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":["+evidence+"],\"resumeQuote\":\"\"}]}"); });
        var service=new PersonalJobAnalysisService(db,json,model,credits,tx,List.of(source),10,true);
        var inserted=new java.util.concurrent.CountDownLatch(1); var commit=new java.util.concurrent.CountDownLatch(1);
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var analysis=pool.submit(() -> { try { service.analyze(account,version); return false; } catch (org.springframework.web.server.ResponseStatusException expected) { return true; } });
            assertThat(generating.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var writer=pool.submit(() -> tx.executeWithoutResult(status -> {
                capabilities.recordEvidence(account,"sql",new com.fieldward.mentor.CapabilityService.EvidenceInput("LEARNING","new","NEEDS_PRACTICE"));
                inserted.countDown();
                try { if (!commit.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("timeout"); } catch (InterruptedException e) { throw new IllegalStateException(e); }
            }));
            assertThat(inserted.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            continueModel.countDown(); commit.countDown();
            writer.get(10,java.util.concurrent.TimeUnit.SECONDS);
            assertThat(analysis.get(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='SETTLED'",Integer.class,account)).isZero();
            assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='RELEASED'",Integer.class,account)).isEqualTo(1);
        } finally { continueModel.countDown(); commit.countDown(); pool.shutdownNow(); }
    }

    @Test void newResumeBeforeSettlementCannotChargeForStaleSnapshot() throws Exception {
        String unique=java.util.UUID.randomUUID().toString();
        long account=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+"@test");
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','SQL','https://example.com/job') RETURNING id",Long.class,job);
        var session=java.util.UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,? ,?,'DIAGNOSIS','PHONE','COMPLETED')",session,account,unique);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'x','{}','{}')",session,account);
        long evidence=db.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING','old','PASSED') RETURNING id",Long.class,account);
        var source=mock(JobSource.class); when(source.id()).thenReturn(unique); when(source.authorized()).thenReturn(true); when(source.allowedHosts()).thenReturn(java.util.Set.of("example.com"));
        var model=mock(MentorModel.class); when(model.available()).thenReturn(true);
        var generating=new java.util.concurrent.CountDownLatch(1); var continueModel=new java.util.concurrent.CountDownLatch(1);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenAnswer(inv -> { generating.countDown(); if (!continueModel.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("timeout"); return json.readTree("{\"clauses\":[{\"text\":\"SQL\",\"kind\":\"TECHNICAL\"}],\"percent\":100,\"findings\":[{\"requirement\":\"SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":["+evidence+"],\"resumeQuote\":\"\"}]}"); });
        var service=new PersonalJobAnalysisService(db,json,model,credits,tx,List.of(source),10,true);
        var pool=java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var analysis=pool.submit(() -> { try { service.analyze(account,version); return false; } catch (org.springframework.web.server.ResponseStatusException expected) { return true; } });
            assertThat(generating.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            tx.executeWithoutResult(status -> {
                db.queryForObject("SELECT id FROM accounts WHERE id=? FOR NO KEY UPDATE",Long.class,account);
                db.update("INSERT INTO resume_versions(account_id,version,content) VALUES (?,1,CAST('{}' AS jsonb))",account);
            });
            continueModel.countDown();
            assertThat(analysis.get(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='SETTLED'",Integer.class,account)).isZero();
            assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='RELEASED'",Integer.class,account)).isEqualTo(1);
        } finally { continueModel.countDown(); pool.shutdownNow(); }
    }

    @Test void disabledAccountCannotStartOrSettleAnalysis() throws Exception {
        String unique=java.util.UUID.randomUUID().toString();
        long account=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+"@test");
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','SQL','https://example.com/job') RETURNING id",Long.class,job);
        var session=java.util.UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,? ,?,'DIAGNOSIS','PHONE','COMPLETED')",session,account,unique);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'x','{}','{}')",session,account);
        long evidence=db.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING','old','PASSED') RETURNING id",Long.class,account);
        var source=mock(JobSource.class); when(source.id()).thenReturn(unique); when(source.authorized()).thenReturn(true); when(source.allowedHosts()).thenReturn(java.util.Set.of("example.com"));
        var model=mock(MentorModel.class); when(model.available()).thenReturn(true);
        var service=new PersonalJobAnalysisService(db,json,model,credits,tx,List.of(source),10,true);
        db.update("UPDATE accounts SET enabled=false WHERE id=?",account);
        assertThatThrownBy(() -> service.analyze(account,version)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        verify(model,never()).completeJson(anyString(),any(),anyInt(),any(),any());
        db.update("UPDATE accounts SET enabled=true WHERE id=?",account);
        var entered=new java.util.concurrent.CountDownLatch(1); var resume=new java.util.concurrent.CountDownLatch(1);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenAnswer(inv -> { entered.countDown(); if (!resume.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("timeout"); return json.readTree("{\"clauses\":[{\"text\":\"SQL\",\"kind\":\"TECHNICAL\"}],\"percent\":100,\"findings\":[{\"requirement\":\"SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":["+evidence+"],\"resumeQuote\":\"\"}]}"); });
        var pool=java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var result=pool.submit(() -> { try { service.analyze(account,version); return false; } catch (org.springframework.web.server.ResponseStatusException expected) { return true; } });
            assertThat(entered.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            db.update("UPDATE accounts SET enabled=false WHERE id=?",account);
            resume.countDown();
            assertThat(result.get(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='SETTLED'",Integer.class,account)).isZero();
            assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='RELEASED'",Integer.class,account)).isEqualTo(1);
        } finally { resume.countDown(); pool.shutdownNow(); }
    }

    @Test void scanSkipsDisabledStudents() {
        String unique=java.util.UUID.randomUUID().toString(); long[] accounts=new long[2];
        for (int i=0;i<2;i++) {
            accounts[i]=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+i+"@test");
            var session=java.util.UUID.randomUUID();
            db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,? ,?,'DIAGNOSIS','PHONE','COMPLETED')",session,accounts[i],unique+i);
            db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'x','{}','{}')",session,accounts[i]);
        }
        db.update("UPDATE accounts SET enabled=false WHERE id=?",accounts[0]);
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','SQL','https://example.com/job') RETURNING id",Long.class,job);
        db.update("UPDATE personal_analysis_scan_cursor SET last_account=? WHERE id=true",accounts[0]-1);
        var worker=new PersonalJobAnalysisWorker(db,mock(PersonalJobAnalysisService.class),mock(MentorModel.class),tx,true);
        try {
            long[] next=tx.execute(status -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(worker,"next"));
            assertThat(next[0]).isEqualTo(accounts[1]);
        } finally { worker.destroy(); }
    }

    @Test void defaultConfigurationEnablesAutomaticMatching() {
        assertThat(org.springframework.test.util.ReflectionTestUtils.getField(configuredService,"enabled")).isEqualTo(true);
    }
    @Test void unconfiguredModelNeverReservesCredits() throws Exception {
        String unique=java.util.UUID.randomUUID().toString();
        long account=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'x','x','STUDENT') RETURNING id",Long.class,unique+"@test");
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'test',true)",unique);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,'one') RETURNING id",Long.class,unique);
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','SQL','https://example.com/job') RETURNING id",Long.class,job);
        var session=java.util.UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,? ,?,'DIAGNOSIS','PHONE','COMPLETED')",session,account,unique);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'x','{}','{}')",session,account);
        var source=mock(JobSource.class); when(source.id()).thenReturn(unique); when(source.authorized()).thenReturn(true); when(source.allowedHosts()).thenReturn(java.util.Set.of("example.com"));
        var model=mock(MentorModel.class);
        var service=new PersonalJobAnalysisService(db,json,model,credits,tx,List.of(source),10,true);
        assertThatThrownBy(() -> service.analyze(account,version)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=?",Integer.class,account)).isZero();
        verify(model,never()).completeJson(anyString(),any(),anyInt(),any(),any());
    }

}
