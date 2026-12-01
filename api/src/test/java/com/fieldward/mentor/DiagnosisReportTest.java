package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import static org.assertj.core.api.Assertions.*;

class DiagnosisReportTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired DiagnosisReports reports;
    @Autowired DiagnosisAtomicCompletion atomicCompletion;
    @Autowired CapabilityService capabilities;
    @Autowired DiagnosisSessions diagnosisSessions;
    @Autowired com.fieldward.realtime.RealtimeSessionService realtimeSessions;
    @Autowired CareerPlans plans;
    @Autowired org.springframework.transaction.support.TransactionTemplate transaction;
    @Autowired org.apache.ibatis.session.SqlSession sqlSession;
    @Test @Transactional
    void recoveryCompletionRequiresOriginalOperationAndIsIdempotent() {
        long owner = account("atomic-recovery-owner");
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", owner);
        long assessment = db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt) VALUES (?,1,'java-backend',?,'WAITING_TEXT',1) RETURNING id", Long.class, owner, "a".repeat(64));
        db.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?)", owner, assessment);
        UUID session = UUID.randomUUID(), operation = UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','ACTIVE')", session, owner, session.toString());
        reports.bind(owner, session, "java-backend");
        long epoch = realtimeSessions.registerDiagnosisOperation(owner, session, operation);
        db.update("UPDATE realtime_sessions SET status='PAUSED' WHERE id=?", session);
        var input = new DiagnosisReports.Input("java-backend", "summary", List.of(), null);
        assertThatThrownBy(() -> atomicCompletion.recover(owner, session, UUID.randomUUID(), "finish", "report", epoch, input)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        var result = atomicCompletion.recover(owner, session, operation, "finish", "report", epoch, input);
        assertThat(atomicCompletion.recover(owner, session, operation, "finish", "report", epoch, input)).isEqualTo(result);
    }
    @Test @Transactional
    void atomicCompletionPersistsReportAndSupportsIdenticalRetry() {
        long owner = account("atomic-report-owner");
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", owner);
        long assessment = db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt) VALUES (?,1,'java-backend',?,'WAITING_TEXT',1) RETURNING id", Long.class, owner, "a".repeat(64));
        db.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?)", owner, assessment);
        UUID session = UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','ACTIVE')", session, owner, session.toString());
        reports.bind(owner, session, "java-backend");
        db.update("UPDATE realtime_sessions SET status='PAUSED' WHERE id=?", session);
        var input = new DiagnosisReports.Input("java-backend", "summary", List.of(), null);
        var result = atomicCompletion.complete(owner, session, "finish", "report", 0, input);
        assertThat(atomicCompletion.complete(owner, session, "finish", "report", 0, input)).isEqualTo(result);
        assertThat(reports.get(owner, session)).isEqualTo(result);
    }
    @Test
    void atomicCompletionRollsBackFinishWhenReportInvalid() {
        long owner = account("atomic-rollback-owner");
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", owner);
        long assessment = db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt) VALUES (?,1,'java-backend',?,'WAITING_TEXT',1) RETURNING id", Long.class, owner, "a".repeat(64));
        db.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?)", owner, assessment);
        UUID session = UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','ACTIVE')", session, owner, session.toString());
        reports.bind(owner, session, "java-backend");
        db.update("UPDATE realtime_sessions SET status='PAUSED' WHERE id=?", session);
        var invalid = new DiagnosisReports.Input("wrong-direction", "summary", List.of(), null);
        assertThatThrownBy(() -> atomicCompletion.complete(owner, session, "finish", "report", 0, invalid)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(db.queryForObject("SELECT status FROM realtime_sessions WHERE id=?", String.class, session)).isEqualTo("PAUSED");
        assertThat(db.queryForObject("SELECT count(*) FROM diagnosis_reports WHERE session_id=?", Integer.class, session)).isZero();
    }
    @Test
    void concurrentAtomicCompletionCreatesOneReport() throws Exception {
        long owner = account("atomic-concurrent-owner");
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", owner);
        long assessment = db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt) VALUES (?,1,'java-backend',?,'WAITING_TEXT',1) RETURNING id", Long.class, owner, "a".repeat(64));
        db.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?)", owner, assessment);
        UUID session = UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','ACTIVE')", session, owner, session.toString());
        reports.bind(owner, session, "java-backend");
        db.update("UPDATE realtime_sessions SET status='PAUSED' WHERE id=?", session);
        var input = new DiagnosisReports.Input("java-backend", "summary", List.of(), null);
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var start = new java.util.concurrent.CountDownLatch(1);
            var first = executor.submit(() -> { start.await(); return atomicCompletion.complete(owner, session, "finish", "report", 0, input); });
            var second = executor.submit(() -> { start.await(); return atomicCompletion.complete(owner, session, "finish", "report", 0, input); });
            start.countDown();
            assertThat(first.get(10, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(second.get(10, java.util.concurrent.TimeUnit.SECONDS));
        }
        assertThat(db.queryForObject("SELECT count(*) FROM diagnosis_reports WHERE session_id=?", Integer.class, session)).isEqualTo(1);
    }
    @Test @Transactional
    void completedReportIsPrivateIdempotentAndOnlyMarksSupportedCapabilities() {
        long owner = account("report-owner"), other = account("report-other");
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", owner);
        long assessment = db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt) VALUES (?,1,'java-backend',?,'WAITING_TEXT',1) RETURNING id", Long.class, owner, "a".repeat(64));
        db.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?)", owner, assessment);
        db.update("UPDATE career_assessments SET status='READY', report=CAST(? AS jsonb) WHERE id=?", "{\"matchPercent\":80,\"stage\":\"INTERVIEW_READY\",\"interviewThreshold\":60,\"coreCovered\":true,\"sourceQuality\":\"READABLE\",\"skills\":[],\"roadmap\":[],\"analysisVersion\":4,\"topicSuggestions\":{}}", assessment);
        assertThat(plans.current(owner).report().matchPercent()).isNull();
        assertThat(plans.current(owner).report().stage()).isEqualTo(CareerFit.Stage.INTERVIEW_READY);
        UUID session = UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status,finish_request) VALUES (?,?,?,'DIAGNOSIS','PHONE','ACTIVE',NULL)", session, owner, session.toString());
        reports.bind(owner, session, "java-backend");
        db.update("UPDATE realtime_sessions SET status='COMPLETED', finish_request='finish' WHERE id=?", session);
        assertThatThrownBy(() -> reports.bind(other, session, "data-engineering")).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThatThrownBy(() -> reports.complete(owner, session, "wrong", new DiagnosisReports.Input("data-engineering", "总结", List.of(), null))).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        long switched = db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt) VALUES (?,1,'data-engineering',?,'WAITING_TEXT',1) RETURNING id", Long.class, owner, "b".repeat(64));
        db.update("UPDATE career_targets SET assessment_id=? WHERE account_id=?", switched, owner);
        var input = new DiagnosisReports.Input("java-backend", "总结", List.of(new DiagnosisReports.Finding("sql", "PASSED", "能解释查询")), null);
        var report = reports.complete(owner, session, "request", input);
        assertThat(report.presentation()).isEqualTo("未评估");
        assertThat(report.pending()).contains("java-backend:api");
        assertThat(reports.complete(owner, session, "request", input)).isEqualTo(report);
        assertThat(capabilities.history(owner, "sql")).hasSize(1);
        assertThatThrownBy(() -> reports.get(other, session)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        db.update("UPDATE career_targets SET assessment_id=? WHERE account_id=?", assessment, owner);
        sqlSession.clearCache();
        assertThat(plans.current(owner).report().matchPercent()).isNull();
        assertThat(reports.hasCompleted(owner)).isTrue();
        assertThat(reports.hasCompleted(other)).isFalse();
    }
    @Test @Transactional
    void contextIsFrozenAndScopedToTheActiveOwnerSession() {
        long owner = account("diagnosis-context-owner"), other = account("diagnosis-context-other");
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{\"skills\":[\"original\"]}')", owner);
        long assessment = db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt) VALUES (?,1,'java-backend',?,'WAITING_TEXT',1) RETURNING id", Long.class, owner, "a".repeat(64));
        db.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?)", owner, assessment);
        UUID session = UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','ACTIVE')", session, owner, session.toString());
        reports.bind(owner, session, "java-backend");
        var initial = reports.context(owner, session);
        db.update("UPDATE resume_versions SET content='{\"skills\":[\"changed\"]}' WHERE account_id=? AND version=1", owner);
        db.update("INSERT INTO career_route_versions(direction_id,version) VALUES ('java-backend',999)");
        assertThat(reports.context(owner, session)).isEqualTo(initial);
        assertThat(initial.resume()).contains("original").doesNotContain("changed");
        assertThat(initial.route()).isNotEmpty();
        assertThatThrownBy(() -> reports.context(other, session)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        db.update("UPDATE realtime_sessions SET status='PAUSED' WHERE id=?", session);
        assertThatThrownBy(() -> reports.context(owner, session)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }
    @Test @Transactional
    void contextUsesLatestResumeAndRequiresCompletedOcr() {
        long owner = account("diagnosis-ocr-owner");
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{\"skills\":[\"old\"]}')", owner);
        long assessment = db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt) VALUES (?,1,'java-backend',?,'WAITING_TEXT',1) RETURNING id", Long.class, owner, "a".repeat(64));
        db.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?)", owner, assessment);
        UUID upload = UUID.randomUUID(), session = UUID.randomUUID();
        db.update("INSERT INTO resume_uploads(account_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes) VALUES (?,?,'scan.pdf','application/pdf',?,'',?)", owner, upload, "b".repeat(64), new byte[]{1});
        db.update("INSERT INTO resume_versions(account_id,version,upload_request_id) VALUES (?,2,?)", owner, upload);
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','ACTIVE')", session, owner, session.toString());
        assertThatThrownBy(() -> reports.bind(owner, session, "java-backend")).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        db.update("INSERT INTO mentor_document_ocr(account_id,sha256,status,attempt,available_at,body) VALUES (?,?,'READY',1,now(),'OCR resume')", owner, "b".repeat(64));
        reports.bind(owner, session, "java-backend");
        db.update("UPDATE mentor_document_ocr SET body='changed' WHERE account_id=?", owner);
        assertThat(reports.context(owner, session).resume()).isEqualTo("OCR resume");
    }
    @Test
    void startingDiagnosisBindsCurrentDirectionAtomicallyAndRejectsMismatches() {
        long owner = account("diagnosis-start-" + UUID.randomUUID());
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", owner);
        long assessment = db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt) VALUES (?,1,'java-backend',?,'WAITING_TEXT',1) RETURNING id", Long.class, owner, "a".repeat(64));
        db.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?)", owner, assessment);
        String invalidRequest = UUID.randomUUID().toString();
        assertThatThrownBy(() -> diagnosisSessions.start(owner, "data-engineering", "PHONE", invalidRequest)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM realtime_sessions WHERE start_request=?", Integer.class, invalidRequest)).isZero();
        String request = UUID.randomUUID().toString();
        var session = diagnosisSessions.start(owner, "java-backend", "PHONE", request);
        assertThat(diagnosisSessions.start(owner, "java-backend", "PHONE", request)).isEqualTo(session);
        assertThat(db.queryForObject("SELECT direction_id FROM diagnosis_session_context WHERE session_id=?", String.class, session.id())).isEqualTo("java-backend");
        assertThatThrownBy(() -> diagnosisSessions.start(owner, "data-engineering", "PHONE", request)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }
    @Test
    void bindingWaitsForConcurrentDirectionSwitchAndRejectsStaleDirection() throws Exception {
        long owner = account("diagnosis-race-" + UUID.randomUUID());
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", owner);
        long original = db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt) VALUES (?,1,'java-backend',?,'WAITING_TEXT',1) RETURNING id", Long.class, owner, "a".repeat(64));
        long next = db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt) VALUES (?,1,'data-engineering',?,'WAITING_TEXT',1) RETURNING id", Long.class, owner, "b".repeat(64));
        db.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?)", owner, original);
        UUID session = UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','ACTIVE')", session, owner, session.toString());
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        var switched = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        try {
            var switching = executor.submit(() -> transaction.executeWithoutResult(status -> {
                db.queryForObject("SELECT id FROM accounts WHERE id=? FOR UPDATE", Long.class, owner);
                db.update("UPDATE career_targets SET assessment_id=? WHERE account_id=?", next, owner);
                switched.countDown();
                try { if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("timed out"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
            }));
            assertThat(switched.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var binding = executor.submit(() -> diagnosisSessions.start(owner, "java-backend", "PHONE", session.toString()));
            assertThatThrownBy(() -> binding.get(300, java.util.concurrent.TimeUnit.MILLISECONDS)).isInstanceOf(java.util.concurrent.TimeoutException.class);
            release.countDown();
            switching.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThatThrownBy(() -> binding.get(5, java.util.concurrent.TimeUnit.SECONDS))
                .isInstanceOf(java.util.concurrent.ExecutionException.class).hasCauseInstanceOf(org.springframework.web.server.ResponseStatusException.class);
            assertThat(db.queryForObject("SELECT count(*) FROM diagnosis_session_context WHERE session_id=?", Integer.class, session)).isZero();
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }
    @Test
    void diagnosisAndOtherPurposeWithSameRequestDoNotDeadlock() throws Exception {
        long owner = account("diagnosis-lock-order-" + UUID.randomUUID());
        String request = UUID.randomUUID().toString();
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        var locked = new java.util.concurrent.CountDownLatch(1);
        var proceed = new java.util.concurrent.CountDownLatch(1);
        try {
            var ordinary = executor.submit(() -> transaction.execute(status -> {
                db.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", Object.class, "realtime-start:" + request);
                locked.countDown();
                try { if (!proceed.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("timed out"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                return realtimeSessions.start(owner, "INTERVIEW", "PHONE", request);
            }));
            assertThat(locked.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var diagnosis = executor.submit(() -> diagnosisSessions.start(owner, "java-backend", "PHONE", request));
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline && db.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type='Lock' AND query LIKE '%pg_advisory_xact_lock%'", Integer.class) == 0) Thread.sleep(20);
            assertThat(db.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type='Lock' AND query LIKE '%pg_advisory_xact_lock%'", Integer.class)).isPositive();
            proceed.countDown();
            assertThat(ordinary.get(5, java.util.concurrent.TimeUnit.SECONDS).purpose()).isEqualTo("INTERVIEW");
            assertThatThrownBy(() -> diagnosis.get(5, java.util.concurrent.TimeUnit.SECONDS)).isInstanceOf(java.util.concurrent.ExecutionException.class).hasCauseInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        } finally {
            proceed.countDown();
            executor.shutdownNow();
        }
    }
    @Test
    void cancellationCommittedBeforeReportRejectsStaleEpoch() throws Exception {
        long owner = account("diagnosis-epoch-" + UUID.randomUUID());
        UUID session = UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status,finish_request) VALUES (?,?,?,'DIAGNOSIS','PHONE','COMPLETED','finish')", session, owner, session.toString());
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        var cancelled = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        try {
            var cancel = executor.submit(() -> transaction.executeWithoutResult(status -> {
                realtimeSessions.cancelDiagnosisEpoch(owner, session, 0);
                cancelled.countDown();
                try { if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("timed out"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
            }));
            assertThat(cancelled.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var report = executor.submit(() -> reports.completeAtEpoch(owner, session, "event", new DiagnosisReports.Input("java-backend", "summary", List.of(), null), 0));
            assertThatThrownBy(() -> report.get(300, java.util.concurrent.TimeUnit.MILLISECONDS)).isInstanceOf(java.util.concurrent.TimeoutException.class);
            release.countDown();
            cancel.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThatThrownBy(() -> report.get(5, java.util.concurrent.TimeUnit.SECONDS)).isInstanceOf(java.util.concurrent.ExecutionException.class).hasCauseInstanceOf(org.springframework.web.server.ResponseStatusException.class);
            assertThat(db.queryForObject("SELECT count(*) FROM diagnosis_reports WHERE session_id=?", Integer.class, session)).isZero();
        } finally { release.countDown(); executor.shutdownNow(); }
    }
    @Test
    void cancelledEpochCannotFinishSession() throws Exception {
        long owner = account("diagnosis-finish-epoch-" + UUID.randomUUID());
        UUID session = UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','PAUSED')", session, owner, session.toString());
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        var cancelled = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        try {
            var cancel = executor.submit(() -> transaction.executeWithoutResult(status -> {
                realtimeSessions.cancelDiagnosisEpoch(owner, session, 0);
                cancelled.countDown();
                try { if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("timed out"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
            }));
            assertThat(cancelled.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var finish = executor.submit(() -> realtimeSessions.finishDiagnosisAtEpoch(owner, session, "finish", 0));
            assertThatThrownBy(() -> finish.get(300, java.util.concurrent.TimeUnit.MILLISECONDS)).isInstanceOf(java.util.concurrent.TimeoutException.class);
            release.countDown();
            cancel.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThatThrownBy(() -> finish.get(5, java.util.concurrent.TimeUnit.SECONDS)).isInstanceOf(java.util.concurrent.ExecutionException.class).hasCauseInstanceOf(org.springframework.web.server.ResponseStatusException.class);
            assertThat(db.queryForObject("SELECT status FROM realtime_sessions WHERE id=?", String.class, session)).isEqualTo("PAUSED");
        } finally { release.countDown(); executor.shutdownNow(); }
    }
    @Test
    void recoveryRequiresMatchingLiveOperationAndEpoch() {
        long owner = account("recover-own-" + UUID.randomUUID());
        long other = account("recover-other-" + UUID.randomUUID());
        UUID session = UUID.randomUUID(), operation = UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','ACTIVE')", session, owner, session.toString());
        long epoch = realtimeSessions.registerDiagnosisOperation(owner, session, operation);
        realtimeSessions.authorizeDiagnosisRecovery(owner, session, operation, epoch);
        assertThatThrownBy(() -> realtimeSessions.authorizeDiagnosisRecovery(other, session, operation, epoch)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThatThrownBy(() -> realtimeSessions.authorizeDiagnosisRecovery(owner, session, UUID.randomUUID(), epoch)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThatThrownBy(() -> realtimeSessions.authorizeDiagnosisRecovery(owner, session, operation, epoch + 1)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        realtimeSessions.cancelDiagnosisOperation(owner, session, operation);
        assertThatThrownBy(() -> realtimeSessions.authorizeDiagnosisRecovery(owner, session, operation, epoch)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThatExceptionOfType(org.springframework.web.server.ResponseStatusException.class)
            .isThrownBy(() -> realtimeSessions.authorizeDiagnosisRecovery(owner, session, operation, epoch))
            .satisfies(e -> assertThat(e.getStatusCode().value()).isEqualTo(410));
        db.update("DELETE FROM realtime_sessions WHERE id=?", session);
        assertThatExceptionOfType(org.springframework.web.server.ResponseStatusException.class)
            .isThrownBy(() -> realtimeSessions.authorizeDiagnosisRecovery(owner, session, operation, epoch))
            .satisfies(e -> assertThat(e.getStatusCode().value()).isEqualTo(410));
    }
    @Test
    void cancellationTombstonePreventsLateOperationRegistration() {
        long owner = account("op-" + UUID.randomUUID());
        UUID session = UUID.randomUUID(), operation = UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','ACTIVE')", session, owner, session.toString());
        realtimeSessions.cancelDiagnosisOperation(owner, session, operation);
        realtimeSessions.cancelDiagnosisOperation(owner, session, operation);
        assertThatThrownBy(() -> realtimeSessions.registerDiagnosisOperation(owner, session, operation))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(db.queryForObject("SELECT diagnosis_epoch FROM realtime_sessions WHERE id=?", Long.class, session)).isZero();
    }
    @Test
    void registeredOperationCancellationIsBoundAndIdempotent() {
        long owner = account("op-own-" + UUID.randomUUID());
        long other = account("op-other-" + UUID.randomUUID());
        UUID session = UUID.randomUUID(), operation = UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','ACTIVE')", session, owner, session.toString());
        assertThat(realtimeSessions.registerDiagnosisOperation(owner, session, operation)).isZero();
        assertThatThrownBy(() -> realtimeSessions.cancelDiagnosisOperation(other, session, operation))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        realtimeSessions.cancelDiagnosisOperation(owner, session, operation);
        realtimeSessions.cancelDiagnosisOperation(owner, session, operation);
        assertThat(db.queryForObject("SELECT diagnosis_epoch FROM realtime_sessions WHERE id=?", Long.class, session)).isEqualTo(1L);
    }
    @Test
    void operationTombstoneIsRemovedWithItsSession() {
        long owner = account("op-del-" + UUID.randomUUID());
        UUID session = UUID.randomUUID(), operation = UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','ACTIVE')", session, owner, session.toString());
        realtimeSessions.cancelDiagnosisOperation(owner, session, operation);
        db.update("DELETE FROM realtime_sessions WHERE id=?", session);
        assertThat(db.queryForObject("SELECT count(*) FROM diagnosis_operations WHERE operation_id=?", Integer.class, operation)).isZero();
    }
    @Test
    void concurrentLateRegistrationWaitsForTombstone() throws Exception {
        long owner = account("op-race-" + UUID.randomUUID());
        UUID session = UUID.randomUUID(), operation = UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','ACTIVE')", session, owner, session.toString());
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        var cancelled = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        try {
            var cancel = executor.submit(() -> transaction.executeWithoutResult(status -> {
                realtimeSessions.cancelDiagnosisOperation(owner, session, operation);
                cancelled.countDown();
                try { if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("timed out"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
            }));
            assertThat(cancelled.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var register = executor.submit(() -> realtimeSessions.registerDiagnosisOperation(owner, session, operation));
            assertThatThrownBy(() -> register.get(300, java.util.concurrent.TimeUnit.MILLISECONDS)).isInstanceOf(java.util.concurrent.TimeoutException.class);
            release.countDown();
            cancel.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThatThrownBy(() -> register.get(5, java.util.concurrent.TimeUnit.SECONDS)).isInstanceOf(java.util.concurrent.ExecutionException.class).hasCauseInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        } finally { release.countDown(); executor.shutdownNow(); }
    }
    @Test
    void distinctOperationsCannotShareAnEpoch() {
        long owner = account("op-share-" + UUID.randomUUID());
        UUID session = UUID.randomUUID(), first = UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','ACTIVE')", session, owner, session.toString());
        realtimeSessions.registerDiagnosisOperation(owner, session, first);
        assertThatThrownBy(() -> realtimeSessions.registerDiagnosisOperation(owner, session, UUID.randomUUID()))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        realtimeSessions.cancelDiagnosisOperation(owner, session, first);
        assertThat(realtimeSessions.registerDiagnosisOperation(owner, session, UUID.randomUUID())).isEqualTo(1L);
    }
    @Test
    void operationRecoveryReportsCommittedResultWithoutClaimingCancellation() {
        long owner = account("op-done-" + UUID.randomUUID());
        UUID session = UUID.randomUUID(), operation = UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','ACTIVE')", session, owner, session.toString());
        realtimeSessions.registerDiagnosisOperation(owner, session, operation);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,?,CAST('{}' AS jsonb),CAST('{}' AS jsonb))", session, owner, "report");
        assertThat(realtimeSessions.cancelDiagnosisOperation(owner, session, operation)).isFalse();
        assertThat(realtimeSessions.cancelDiagnosisOperation(owner, session, operation)).isFalse();
        assertThat(db.queryForObject("SELECT diagnosis_epoch FROM realtime_sessions WHERE id=?", Long.class, session)).isZero();
    }
    private long account(String name) { return db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?, 'fixture','STUDENT') RETURNING id", Long.class, name+"@test.invalid", name); }
}
