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
    void consume(long account, UUID id) { new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(status -> intents.consume(account,id)); }
    long account() { return db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?, 'Test','hash','STUDENT') RETURNING id",Long.class,UUID.randomUUID()+"@test.invalid"); }
    @Test void cancelledExpiredAndForeignIntentsCannotBeConsumed() {
        long owner=account(), other=account();
        var intent=intents.issue(owner);
        assertThatThrownBy(() -> consume(other,intent)).isInstanceOf(RuntimeException.class);
        intents.cancel(owner,intent);
        assertThatThrownBy(() -> consume(owner,intent)).isInstanceOf(RuntimeException.class);
        var expired=intents.issue(owner);
        db.update("UPDATE diagnosis_creation_intents SET expires_at=now()-interval '1 second' WHERE id=?",expired);
        assertThatThrownBy(() -> consume(owner,expired)).isInstanceOf(RuntimeException.class);
    }
    @Test void concurrentConsumeAndCancelHaveOnlyOneWinner() throws Exception {
        long owner=account(); var id=intents.issue(owner);
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2); var latch=new java.util.concurrent.CountDownLatch(1);
        try {
            var a=pool.submit(() -> { latch.await(); try { consume(owner,id); return true; } catch(RuntimeException e){return false;} });
            var b=pool.submit(() -> { latch.await(); try { intents.cancel(owner,id); return true; } catch(RuntimeException e){return false;} });
            latch.countDown(); assertThat(a.get() != b.get()).isTrue();
        } finally {pool.shutdownNow();}
    }
    @Test void consumptionRollsBackWithFailedCreationAndCannotRunWithoutTransaction() {
        long owner=account(); var id=intents.issue(owner);
        assertThatThrownBy(() -> intents.consume(owner,id)).isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        assertThatThrownBy(() -> new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(status -> {intents.consume(owner,id); throw new IllegalStateException("creation failed");})).isInstanceOf(IllegalStateException.class);
        consume(owner,id);
    }
    @Test void expiredIntentsAreCleanedAndCapacityIsBoundedPerAccount() {
        long owner=account(), other=account(); var id=intents.issue(owner);
        db.update("UPDATE diagnosis_creation_intents SET expires_at=now()-interval '1 second' WHERE id=?",id);
        intents.issue(owner);
        assertThat(db.queryForObject("SELECT count(*) FROM diagnosis_creation_intents WHERE id=?",Integer.class,id)).isZero();
        db.update("INSERT INTO diagnosis_creation_intents SELECT gen_random_uuid(),?,now()+interval '5 minutes','ISSUED' FROM generate_series(1,99)",owner);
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
}
