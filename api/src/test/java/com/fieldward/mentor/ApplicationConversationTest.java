package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import com.fieldward.jobs.JobSource;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import static org.assertj.core.api.Assertions.*;

@org.springframework.context.annotation.Import(ApplicationConversationTest.Config.class)
class ApplicationConversationTest extends PostgresIntegrationTest {
    @org.springframework.boot.test.context.TestConfiguration static class Config {
        @org.springframework.context.annotation.Bean JobSource applicationConversationSource() { return new JobSource() {
            public String id() { return "application-chat"; }
            public boolean authorized() { return true; }
            public Set<String> allowedHosts() { return Set.of("example.com"); }
            public SourceBatch fetchChanges(String cursor) { throw new UnsupportedOperationException(); }
        }; }
    }
    @Autowired JdbcTemplate db;
    @Autowired MentorTurns turns;
    @Autowired MentorTurnMapper turnMapper;
    @Autowired MentorGenerationBarrier barrier;
    @Autowired CareerWrites careerWrites;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Autowired org.apache.ibatis.session.SqlSession session;
    @Test @Transactional void explicitChallengeInChatRecordsOnlyOwnedJudgment() {
        long a=account("challenge-chat-"+UUID.randomUUID()); long conversation=conversation(a);
        long evidence=db.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','DIAGNOSIS','chat','NEEDS_PRACTICE') RETURNING id",Long.class,a);
        var turn=turnMapper.start(conversation,null,UUID.randomUUID().toString(),"质疑记录 "+evidence+"：我做过索引优化",75);
        var completed=turns.completeApplicationMessage(turn);
        assertThat(completed.mentorReply()).contains("已记录", "核验");
        assertThat(db.queryForObject("SELECT count(*) FROM capability_challenges WHERE account_id=? AND original_evidence_id=?",Integer.class,a,evidence)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=?",Integer.class,a)).isEqualTo(1);
    }
    @Test void applicationCompletionCanFinishWhileDiagnosisWaitsForConversation() throws Exception {
        long a = account("application-diagnosis-" + UUID.randomUUID());
        long conversation = conversation(a);
        long job = db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('application-chat',?) RETURNING id", Long.class, UUID.randomUUID().toString());
        db.update("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'Java 实习生','SQL','https://example.com/a')", job);
        var claim = careerWrites.claim(a, "java-backend", 1);
        var report = new CareerFit(null, new tools.jackson.databind.json.JsonMapper()).analyze(CareerCatalog.require("java-backend"), new CareerFit.Input("", null, false));
        var turn = turnMapper.start(conversation, null, UUID.randomUUID().toString(), "我已投递Java 实习生", 75);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        var locked = new java.util.concurrent.CountDownLatch(1);
        var proceed = new java.util.concurrent.CountDownLatch(1);
        var appPid = new java.util.concurrent.atomic.AtomicInteger();
        var careerPid = new java.util.concurrent.atomic.AtomicInteger();
        try {
            var completion = executor.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(status -> {
                barrier.lockWriter(conversation);
                appPid.set(db.queryForObject("SELECT pg_backend_pid()", Integer.class));
                locked.countDown();
                try { if (!proceed.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("application timed out"); }
                catch (InterruptedException e) { throw new RuntimeException(e); }
                return turns.completeApplicationMessage(turn);
            }));
            assertThat(locked.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var started = new java.util.concurrent.CountDownLatch(1);
            var diagnosis = executor.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(status -> {
                careerPid.set(db.queryForObject("SELECT pg_backend_pid()", Integer.class));
                started.countDown();
                careerWrites.finish(claim, report);
                return null;
            }));
            assertThat(started.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            boolean blocked = false;
            while (System.nanoTime() < deadline) {
                blocked = Boolean.TRUE.equals(db.queryForObject("SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class, appPid.get(), careerPid.get()));
                if (blocked) break;
                Thread.sleep(10);
            }
            assertThat(blocked).as("diagnosis must wait on application conversation lock").isTrue();
            proceed.countDown();
            assertThat(completion.get(5, java.util.concurrent.TimeUnit.SECONDS).mentorReply()).contains("已投递");
            diagnosis.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(db.queryForObject("SELECT status FROM job_applications WHERE account_id=? AND job_id=?", String.class, a, job)).isEqualTo("APPLIED");
        } finally {
            proceed.countDown();
            executor.shutdownNow();
            db.update("DELETE FROM accounts WHERE id=?", a);
            db.update("DELETE FROM job_versions WHERE job_id=?", job);
            db.update("DELETE FROM jobs WHERE id=?", job);
        }
    }
    @Test @Transactional void sideMessageUpdatesOnceNotifiesMainAndIsIsolated() {
        long a=account("app-chat-a"), b=account("app-chat-b");
        long conversation=conversation(a); conversation(b);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('application-chat','a') RETURNING id",Long.class);
        db.update("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'Java 实习生','SQL','https://example.com/a')",job);
        db.update("UPDATE credit_accounts SET balance=0 WHERE account_id=?",a);
        var side=turns.createSide(a,"投递");
        String request=UUID.randomUUID().toString();
        var turn=turns.claim(a,Long.valueOf(side.id()),request,"我已投递Java 实习生",false);
        assertThat(turns.completeApplicationMessage(turn).mentorReply()).contains("Java 实习生", "已投递");
        session.clearCache();
        assertThat(turns.claim(a,Long.valueOf(side.id()),request,"我已投递Java 实习生",true).status()).isEqualTo(MentorTurnMapper.Status.COMPLETED);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=?",Integer.class,a)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM application_requests WHERE account_id=?",Integer.class,a)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM job_applications WHERE account_id=?",Integer.class,b)).isZero();
        assertThat(turns.history(a,null,null,null,true).turns()).singleElement().satisfies(v -> assertThat(v.mentorReply()).contains("Java 实习生"));
        var ambiguous=turns.claim(a,null,UUID.randomUUID().toString(),"我已投递",false);
        assertThat(turns.completeApplicationMessage(ambiguous).mentorReply()).contains("明确");
        assertThat(db.queryForObject("SELECT count(*) FROM application_requests WHERE account_id=?",Integer.class,a)).isEqualTo(1);
    }
    @Test @Transactional void modelInterpretationSettlesOnceAndReplayDoesNotRepeatTheWrite() throws Exception {
        long a = account("model-app-a"), b = account("model-app-b");
        conversation(a); conversation(b);
        long job = db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('application-chat','model') RETURNING id", Long.class);
        db.update("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'Java 实习生','SQL','https://example.com/a')", job);
        db.update("UPDATE credit_accounts SET balance=10 WHERE account_id=?", a);
        db.update("DELETE FROM credit_stage_reserves WHERE account_id=?", a);
        var side = turns.createSide(a, "进度");
        String request = UUID.randomUUID().toString();
        String message = "我昨天投了Java 实习生。";
        var turn = turns.claim(a, Long.valueOf(side.id()), request, message, true);
        var fake = org.mockito.Mockito.mock(MentorModel.class);
        org.mockito.Mockito.when(fake.completeJson(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.nullable(MentorModel.UsageContext.class)))
                .thenReturn(new tools.jackson.databind.json.JsonMapper().readTree("{\"title\":\"Java 实习生\",\"status\":\"APPLIED\"}"));
        var stream = new MentorStream(turns, fake);
        try {
            var result = stream.interpretApplication(turn);
            assertThat(turns.completeApplicationInterpretation(turn, result.title(), result.status()).mentorReply()).contains("已更新");
        } finally { stream.destroy(); }
        session.clearCache();
        assertThat(turns.claim(a, Long.valueOf(side.id()), request, message, true).status()).isEqualTo(MentorTurnMapper.Status.COMPLETED);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'", Integer.class, a)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM application_requests WHERE account_id=?", Integer.class, a)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM job_applications WHERE account_id=?", Integer.class, b)).isZero();
        assertThat(turns.history(a, null, null, null, true).turns()).singleElement().satisfies(v -> assertThat(v.mentorReply()).contains("Java 实习生"));
    }
    @Test @Transactional void unreliableModelCannotWriteNegatedOrAmbiguousProgress() {
        long a = account("model-unsafe"); conversation(a);
        for (String id : java.util.List.of("unsafe-a", "unsafe-b")) {
            long job = db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('application-chat',?) RETURNING id", Long.class, id);
            db.update("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'岗位','SQL','https://example.com/a')", job);
        }
        db.update("UPDATE credit_accounts SET balance=10 WHERE account_id=?", a);
        db.update("DELETE FROM credit_stage_reserves WHERE account_id=?", a);
        for (String message : java.util.List.of("我没有投了岗位", "我拒绝了岗位的 offer", "我投了岗位")) {
            var turn = turns.claim(a, null, UUID.randomUUID().toString(), message, true);
            assertThat(turns.completeApplicationInterpretation(turn, "岗位", "APPLIED").mentorReply()).contains("明确");
            session.clearCache();
        }
        assertThat(db.queryForObject("SELECT count(*) FROM application_requests WHERE account_id=?", Integer.class, a)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM job_applications WHERE account_id=?", Integer.class, a)).isZero();
    }
    @Test @Transactional void realGenerateRoutesAdviceToMentorAndSettlesOnlyOneReservation() throws Exception {
        long a = account("model-advice"); conversation(a);
        db.update("UPDATE credit_accounts SET balance=10 WHERE account_id=?", a);
        db.update("DELETE FROM credit_stage_reserves WHERE account_id=?", a);
        var turn = turns.claim(a, null, UUID.randomUUID().toString(), "我投了岗位，该如何准备面试？", true);
        var fake = org.mockito.Mockito.mock(MentorModel.class);
        org.mockito.Mockito.doAnswer(invocation -> { ((MentorModel.Delta) invocation.getArgument(1)).accept("先了解岗位要求。"); return null; })
                .when(fake).stream(org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.nullable(MentorModel.UsageContext.class));
        runGenerate(turn, fake, new java.util.concurrent.atomic.AtomicBoolean());
        org.mockito.Mockito.verify(fake).stream(org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.nullable(MentorModel.UsageContext.class));
        org.mockito.Mockito.verify(fake, org.mockito.Mockito.never()).completeJson(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.nullable(MentorModel.UsageContext.class));
        assertThat(db.queryForObject("SELECT status FROM mentor_turns WHERE id=?", String.class, turn.id())).isEqualTo("COMPLETED");
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'", Integer.class, a)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM job_applications WHERE account_id=?", Integer.class, a)).isZero();
    }

    @Test @Transactional void freeApplicationTurnHasNoReservationInUsageContext() {
        long account = account("free-usage-context"); conversation(account);
        var turn = turns.claim(account, null, UUID.randomUUID().toString(), "我已投递未知岗位", true);
        var context = turns.usageContext(turn, "mentor_application_interpretation");
        assertThat(context.accountId()).isEqualTo(account);
        assertThat(context.requestId()).isEqualTo(turn.requestId());
        assertThat(context.reservationId()).isNull();
    }

    @Test @Transactional void realGeneratePersistsSuccessfulModelAssistedUpdate() throws Exception {
        long a = account("model-generate"); conversation(a);
        long job = db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('application-chat','generate') RETURNING id", Long.class);
        db.update("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'岗位','SQL','https://example.com/a')", job);
        db.update("UPDATE credit_accounts SET balance=10 WHERE account_id=?", a);
        db.update("DELETE FROM credit_stage_reserves WHERE account_id=?", a);
        var turn = turns.claim(a, null, UUID.randomUUID().toString(), "我昨天投了岗位", true);
        var fake = org.mockito.Mockito.mock(MentorModel.class);
        org.mockito.Mockito.when(fake.completeJson(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.nullable(MentorModel.UsageContext.class)))
                .thenReturn(new tools.jackson.databind.json.JsonMapper().readTree("{\"title\":\"岗位\",\"status\":\"APPLIED\"}"));
        runGenerate(turn, fake, new java.util.concurrent.atomic.AtomicBoolean());
        assertThat(db.queryForObject("SELECT status FROM mentor_turns WHERE id=?", String.class, turn.id())).isEqualTo("COMPLETED");
        assertThat(db.queryForObject("SELECT status FROM job_applications WHERE account_id=? AND job_id=?", String.class, a, job)).isEqualTo("APPLIED");
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'", Integer.class, a)).isEqualTo(1);
    }

    @Test @Transactional void modelFailureInterruptsAndReleasesReservation() throws Exception {
        long a = account("model-failure"); conversation(a);
        db.update("UPDATE credit_accounts SET balance=10 WHERE account_id=?", a);
        db.update("DELETE FROM credit_stage_reserves WHERE account_id=?", a);
        var turn = turns.claim(a, null, UUID.randomUUID().toString(), "我昨天投了岗位", true);
        var fake = org.mockito.Mockito.mock(MentorModel.class);
        org.mockito.Mockito.when(fake.completeJson(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.nullable(MentorModel.UsageContext.class))).thenThrow(new java.io.IOException("unavailable"));
        runGenerate(turn, fake, new java.util.concurrent.atomic.AtomicBoolean());
        assertThat(db.queryForObject("SELECT status FROM mentor_turns WHERE id=?", String.class, turn.id())).isEqualTo("INTERRUPTED");
        assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE account_id=?", String.class, a)).isEqualTo("RELEASED");
        assertThat(db.queryForObject("SELECT count(*) FROM job_applications WHERE account_id=?", Integer.class, a)).isZero();
    }

    @Test @Transactional void disconnectAfterExtractionDoesNotWriteProgress() throws Exception {
        long a = account("model-disconnect"); conversation(a);
        db.update("UPDATE credit_accounts SET balance=10 WHERE account_id=?", a);
        db.update("DELETE FROM credit_stage_reserves WHERE account_id=?", a);
        var turn = turns.claim(a, null, UUID.randomUUID().toString(), "我昨天投了岗位", true);
        var finished = new java.util.concurrent.atomic.AtomicBoolean();
        var fake = org.mockito.Mockito.mock(MentorModel.class);
        org.mockito.Mockito.when(fake.completeJson(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.nullable(MentorModel.UsageContext.class))).thenAnswer(invocation -> {
            finished.set(true); turns.interrupt(turn);
            return new tools.jackson.databind.json.JsonMapper().readTree("{\"title\":\"岗位\",\"status\":\"APPLIED\"}");
        });
        runGenerate(turn, fake, finished);
        assertThat(db.queryForObject("SELECT status FROM mentor_turns WHERE id=?", String.class, turn.id())).isEqualTo("INTERRUPTED");
        assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE account_id=?", String.class, a)).isEqualTo("RELEASED");
        assertThat(db.queryForObject("SELECT count(*) FROM job_applications WHERE account_id=?", Integer.class, a)).isZero();
    }

    @Test @Transactional void contextRejectsEpochChangedAfterClaim() {
        long a = account("claim-epoch"); long conversation = conversation(a);
        db.update("UPDATE credit_accounts SET balance=10 WHERE account_id=?", a);
        db.update("DELETE FROM credit_stage_reserves WHERE account_id=?", a);
        var turn = turns.claim(a, null, UUID.randomUUID().toString(), "请帮我准备面试", true);
        db.update("UPDATE mentor_main_conversations SET generation_epoch=generation_epoch+1 WHERE id=?", conversation);
        assertThatThrownBy(() -> turns.context(turn)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }

    @Test @Transactional void retryCapturesNewEpochAndKeepsReservationsSeparate() {
        long a = account("claim-retry-epoch"); long conversation = conversation(a);
        db.update("UPDATE credit_accounts SET balance=10 WHERE account_id=?", a);
        db.update("DELETE FROM credit_stage_reserves WHERE account_id=?", a);
        String request = UUID.randomUUID().toString();
        var first = turns.claim(a, null, request, "请帮我准备面试", true);
        turns.interrupt(first);
        db.update("UPDATE mentor_main_conversations SET generation_epoch=generation_epoch+1 WHERE id=?", conversation);
        var retry = turns.claim(a, null, request, "请帮我准备面试", true);
        assertThat(retry.id()).isEqualTo(first.id());
        assertThat(retry.attempt()).isEqualTo(first.attempt()+1);
        assertThat(db.queryForList("SELECT generation_epoch FROM mentor_generation_contexts WHERE turn_id=? ORDER BY attempt", Long.class, first.id())).containsExactly(0L, 1L);
        assertThatThrownBy(() -> turns.context(first)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(turns.context(retry).messages()).isNotEmpty();
        assertThat(db.queryForList("SELECT status FROM credit_reservations WHERE account_id=?", String.class, a)).containsExactlyInAnyOrder("RELEASED", "ACTIVE");
    }

    private void runGenerate(MentorTurnMapper.StoredTurn turn, MentorModel fake, java.util.concurrent.atomic.AtomicBoolean finished) throws Exception {
        var stream = new MentorStream(turns, fake);
        try {
            var generate = MentorStream.class.getDeclaredMethod("generate", org.springframework.web.servlet.mvc.method.annotation.SseEmitter.class, MentorTurnMapper.StoredTurn.class, java.util.concurrent.atomic.AtomicBoolean.class);
            generate.setAccessible(true);
            generate.invoke(stream, org.mockito.Mockito.mock(org.springframework.web.servlet.mvc.method.annotation.SseEmitter.class), turn, finished);
        } finally { stream.destroy(); }
    }
    private long account(String name) { return db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?, 'x','STUDENT') RETURNING id",Long.class,name+"@test.invalid",name); }
    private long conversation(long id) { db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')",id); return db.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version,career_onboarding_required) VALUES (?,1,false) RETURNING id",Long.class,id); }
}
