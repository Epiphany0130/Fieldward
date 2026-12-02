package com.fieldward.realtime;

import com.fieldward.PostgresIntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.*;

class DiagnosisIntentTest extends PostgresIntegrationTest {
    @Autowired DiagnosisIntent intents;
    @Autowired JdbcTemplate db;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
    long account() { return db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?, 'Test','hash','STUDENT') RETURNING id",Long.class,UUID.randomUUID()+"@test.invalid"); }
    void profile(long owner) {
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,CAST(? AS jsonb))",owner,"{\"name\":\"测试\",\"school\":\"学校\"}");
        long a=db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt) VALUES (?,1,'java-backend',?,'WAITING_TEXT',1) RETURNING id",Long.class,owner,"a".repeat(64));
        db.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?)",owner,a);
    }
    @Test void startRetryIsIdempotentAndCancellationNeverRefundsStartedProvider() {
        long owner=account(), other=account(); profile(owner); var id=intents.issue(owner);
        assertThatThrownBy(() -> intents.start(other,id,"java-backend","PHONE")).isInstanceOf(RuntimeException.class);
        var first=intents.start(owner,id,"java-backend","PHONE");
        assertThat(intents.start(owner,id,"java-backend","PHONE").id()).isEqualTo(first.id());
        assertThatThrownBy(() -> intents.start(owner,id,"java-backend","VIDEO")).isInstanceOf(RuntimeException.class);
        db.update("UPDATE realtime_provider_gate SET state='STARTED' WHERE session_id=?",first.id());
        assertThatThrownBy(() -> intents.cancel(owner,id)).isInstanceOf(RuntimeException.class);
        assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE request_id=?",String.class,"realtime:"+first.id()+":0")).isEqualTo("ACTIVE");
    }
    @Test void intentCancelledBeforeStartCannotCreateSession() {
        long owner=account(); profile(owner); var id=intents.issue(owner); intents.cancel(owner,id);
        assertThatThrownBy(() -> intents.start(owner,id,"java-backend","PHONE")).isInstanceOf(RuntimeException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM realtime_sessions WHERE account_id=?",Integer.class,owner)).isZero();
    }
    @Test void concurrentRealStartAndCancelNeverLeaveUnusedActiveReservation() throws Exception {
        long owner=account(); profile(owner); var id=intents.issue(owner);
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2); var latch=new java.util.concurrent.CountDownLatch(1);
        try {
            var a=pool.submit(() -> {latch.await(); try {intents.start(owner,id,"java-backend","PHONE");} catch(org.springframework.web.server.ResponseStatusException ignored) {} return null;});
            var b=pool.submit(() -> {latch.await(); intents.cancel(owner,id); return null;});
            latch.countDown(); a.get(); b.get();
            assertThat(db.queryForObject("SELECT count(*) FROM realtime_sessions s JOIN credit_reservations r ON r.request_id='realtime:' || s.id || ':0' WHERE s.account_id=? AND r.status='ACTIVE'",Integer.class,owner)).isZero();
        } finally {pool.shutdownNow();}
    }
    @Test void expiredConsumedIntentRemainsAvailableToResolveActiveReservation() {
        long owner=account(); profile(owner); var id=intents.issue(owner);
        var session=intents.start(owner,id,"java-backend","PHONE");
        db.update("UPDATE diagnosis_creation_intents SET expires_at=now()-interval '1 second' WHERE id=?",id);
        intents.issue(owner);
        intents.cancel(owner,id);
        assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE request_id=?",String.class,"realtime:"+session.id()+":0")).isEqualTo("RELEASED");
    }
    @Test void cancelledExpiredAndForeignIntentsCannotBeConsumed() {
        long owner=account(), other=account();
        var intent=intents.issue(owner);
        assertThatThrownBy(() -> intents.start(other,intent,"java-backend","PHONE")).isInstanceOf(RuntimeException.class);
        intents.cancel(owner,intent);
        assertThatThrownBy(() -> intents.start(owner,intent,"java-backend","PHONE")).isInstanceOf(RuntimeException.class);
        var expired=intents.issue(owner);
        db.update("UPDATE diagnosis_creation_intents SET expires_at=now()-interval '1 second' WHERE id=?",expired);
        assertThatThrownBy(() -> intents.start(owner,expired,"java-backend","PHONE")).isInstanceOf(RuntimeException.class);
    }
    @Test void consumptionRollsBackWithFailedCreationAndCannotRunWithoutTransaction() {
        long owner=account(); var id=intents.issue(owner);
        assertThatThrownBy(() -> intents.start(owner,id,"java-backend","PHONE")).isInstanceOf(RuntimeException.class);
        profile(owner);
        assertThat(intents.start(owner,id,"java-backend","PHONE")).isNotNull();
    }
    @Test void expiredIntentsAreCleanedAndCapacityIsBoundedPerAccount() {
        long owner=account(), other=account(); var id=intents.issue(owner);
        db.update("UPDATE diagnosis_creation_intents SET expires_at=now()-interval '1 second' WHERE id=?",id);
        intents.issue(owner);
        assertThat(db.queryForObject("SELECT count(*) FROM diagnosis_creation_intents WHERE id=?",Integer.class,id)).isZero();
        db.update("INSERT INTO diagnosis_creation_intents(id,account_id,expires_at,state) SELECT gen_random_uuid(),?,now()+interval '5 minutes','ISSUED' FROM generate_series(1,99)",owner);
        assertThatThrownBy(() -> intents.issue(owner)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(intents.issue(other)).isNotNull();
    }
    @Test void issuingCleansExpiredIntentsFromOtherAccountsWithoutTouchingValidOnes() {
        long dormant=account(), active=account(); var expired=intents.issue(dormant); var valid=intents.issue(dormant);
        db.update("UPDATE diagnosis_creation_intents SET expires_at=now()-interval '1 second' WHERE id=?",expired);
        intents.issue(active);
        assertThat(db.queryForObject("SELECT count(*) FROM diagnosis_creation_intents WHERE id=?",Integer.class,expired)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM diagnosis_creation_intents WHERE id=?",Integer.class,valid)).isEqualTo(1);
    }
    @Test void issueGetsFullLifetimeAfterWaitingForAccountLock() throws Exception {
        long owner=account(); var locked=new java.util.concurrent.CountDownLatch(1); var release=new java.util.concurrent.CountDownLatch(1);
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var holder=pool.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactions).execute(status -> {
                db.queryForObject("SELECT id FROM accounts WHERE id=? FOR UPDATE",Long.class,owner); locked.countDown();
                try { release.await(); } catch(InterruptedException e){Thread.currentThread().interrupt(); throw new RuntimeException(e);} return null;
            }));
            assertThat(locked.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var issue=pool.submit(() -> intents.issue(owner));
            Thread.sleep(1500); release.countDown(); var id=issue.get(); holder.get();
            double remaining=db.queryForObject("SELECT extract(epoch from (expires_at-clock_timestamp())) FROM diagnosis_creation_intents WHERE id=?",Double.class,id);
            assertThat(remaining).isGreaterThan(299.0);
        } finally {release.countDown();pool.shutdownNow();}
    }
    @Test void accountDeletionSerializesWithStartAndCancel() throws Exception {
        long owner=account(); var startId=intents.issue(owner); var cancelId=intents.issue(owner);
        var locked=new java.util.concurrent.CountDownLatch(1); var release=new java.util.concurrent.CountDownLatch(1);
        var pool=java.util.concurrent.Executors.newFixedThreadPool(3);
        try {
            var deleter=pool.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactions).execute(status -> {
                db.update("DELETE FROM accounts WHERE id=?",owner); locked.countDown();
                try { release.await(); } catch(InterruptedException e){Thread.currentThread().interrupt(); throw new RuntimeException(e);} return null;
            }));
            assertThat(locked.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var start=pool.submit(() -> {try {intents.start(owner,startId,"java-backend","PHONE"); return false;} catch(org.springframework.web.server.ResponseStatusException e){return true;}});
            var cancel=pool.submit(() -> {try {intents.cancel(owner,cancelId); return false;} catch(org.springframework.web.server.ResponseStatusException e){return true;}});
            release.countDown(); deleter.get(5,java.util.concurrent.TimeUnit.SECONDS);
            assertThat(start.get(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue(); assertThat(cancel.get(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(db.queryForObject("SELECT count(*) FROM diagnosis_creation_intents WHERE account_id=?",Integer.class,owner)).isZero();
        } finally {release.countDown();pool.shutdownNow();}
    }
}
