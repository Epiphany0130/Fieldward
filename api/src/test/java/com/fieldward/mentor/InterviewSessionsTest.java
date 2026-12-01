package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import static org.assertj.core.api.Assertions.*;

class InterviewSessionsTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired InterviewSessions interviews;
    @Autowired com.fieldward.realtime.RealtimeSessionService realtime;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean com.fieldward.jobs.InterviewJobContext jobs;

    @Test @Transactional void bindsJobAndSelectedResumeForOwnerAndRejectsChangedRetry() {
        long owner=account(), other=account();
        db.update("INSERT INTO resume_versions(account_id,version,content) VALUES (?,1,CAST(? AS jsonb)),(?,2,CAST(? AS jsonb))",owner,"{\"skills\":[{\"name\":\"first\"}]}",owner,"{\"skills\":[{\"name\":\"second\"}]}");
        db.update("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1)",owner);
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('lever-weride','source',true) ON CONFLICT(id) DO UPDATE SET authorized=true");
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('lever-weride',?) RETURNING id",Long.class,UUID.randomUUID().toString());
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'后端实习','Java and SQL','https://jobs.lever.co/weride/test') RETURNING id",Long.class,job);
        String request=UUID.randomUUID().toString();
        var session=interviews.start(owner,"PHONE",request,1L,version,null);
        assertThat(interviews.start(owner,"PHONE",request,1L,version,null)).isEqualTo(session);
        var context=interviews.context(owner,session.id());
        assertThat(context.resume()).contains("first").doesNotContain("second");
        assertThat(context.jobTitle()).isEqualTo("后端实习");
        assertThat(context.jobRequirements()).isEqualTo("Java and SQL");
        assertThatThrownBy(() -> interviews.context(other,session.id())).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThatThrownBy(() -> interviews.start(owner,"PHONE",request,2L,version,null)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThatThrownBy(() -> interviews.start(other,"PHONE",UUID.randomUUID().toString(),1L,version,null)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        db.update("UPDATE jobs SET status='SOURCE_CLOSED' WHERE id=?",job);
        assertThat(interviews.context(owner,session.id()).jobRequirements()).isEqualTo("Java and SQL");
        assertThatThrownBy(() -> interviews.start(owner,"PHONE",UUID.randomUUID().toString(),1L,version,null)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        db.update("UPDATE jobs SET status='ACTIVE' WHERE id=?",job);
        db.update("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'changed','SQL','https://jobs.lever.co/weride/test')",job);
        assertThat(interviews.context(owner,session.id()).jobRequirements()).isEqualTo("Java and SQL");
        assertThatThrownBy(() -> interviews.start(owner,"PHONE",UUID.randomUUID().toString(),1L,version,null)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        realtime.finish(owner,session.id(),"finish");
        assertThatThrownBy(() -> interviews.context(owner,session.id())).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }
    @Test @Transactional void directionInterviewRejectsAmbiguousTargetsAndMissingResume() {
        long owner=account();
        db.update("INSERT INTO resume_versions(account_id,version,content) VALUES (?,1,'{\"skills\":[{\"name\":\"sql\"}]}')",owner);
        db.update("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1)",owner);
        String request=UUID.randomUUID().toString();
        var interview=interviews.start(owner,"VIDEO",request,1L,null,"java-backend");
        assertThat(interviews.context(owner,interview.id()).directionTitle()).contains("Java");
        assertThatThrownBy(() -> interviews.start(owner,"VIDEO",UUID.randomUUID().toString(),1L,5L,"java-backend")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> interviews.start(owner,"PHONE",UUID.randomUUID().toString(),99L,null,"java-backend")).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }
    @Test void finishWaitsUntilAuthorizedContextReadCompletes() throws Exception {
        long owner=account();
        db.update("INSERT INTO resume_versions(account_id,version,content) VALUES (?,1,'{\"skills\":[{\"name\":\"sql\"}]}')",owner);
        db.update("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1)",owner);
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('lever-weride','source',true) ON CONFLICT(id) DO UPDATE SET authorized=true");
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('lever-weride',?) RETURNING id",Long.class,UUID.randomUUID().toString());
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'岗位','SQL','https://jobs.lever.co/weride/test') RETURNING id",Long.class,job);
        var session=interviews.start(owner,"PHONE",UUID.randomUUID().toString(),1L,version,null);
        var reached=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        org.mockito.Mockito.doAnswer(invocation -> {
            reached.countDown();
            if (!release.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("timeout");
            return invocation.callRealMethod();
        }).when(jobs).get(version,false);
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var read=pool.submit(() -> interviews.context(owner,session.id()));
            assertThat(reached.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var finish=pool.submit(() -> realtime.finish(owner,session.id(),"finish-concurrent"));
            assertThatThrownBy(() -> finish.get(300,java.util.concurrent.TimeUnit.MILLISECONDS)).isInstanceOf(java.util.concurrent.TimeoutException.class);
            release.countDown();
            assertThat(read.get(5,java.util.concurrent.TimeUnit.SECONDS).jobTitle()).isEqualTo("岗位");
            assertThat(finish.get(5,java.util.concurrent.TimeUnit.SECONDS).status()).isEqualTo("COMPLETED");
            assertThatThrownBy(() -> interviews.context(owner,session.id())).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        } finally { release.countDown(); pool.shutdownNow(); }
    }
    @Test @Transactional void cannotAttachNewContextToAnExistingUnboundSession() {
        long owner=account();
        db.update("INSERT INTO resume_versions(account_id,version,content) VALUES (?,1,'{\"skills\":[{\"name\":\"sql\"}]}')",owner);
        db.update("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1)",owner);
        String request=UUID.randomUUID().toString();
        var previous=realtime.start(owner,"INTERVIEW","PHONE",request);
        assertThatThrownBy(() -> interviews.start(owner,"PHONE",request,1L,null,"java-backend"))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM interview_session_context WHERE session_id=?",Integer.class,previous.id())).isZero();
    }
    private long account() { return db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'fixture','x','STUDENT') RETURNING id",Long.class,UUID.randomUUID()+"@test.invalid"); }
}
