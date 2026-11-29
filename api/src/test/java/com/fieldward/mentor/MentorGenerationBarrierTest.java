package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

class MentorGenerationBarrierTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired MentorGenerationBarrier barrier;
    @Autowired PlatformTransactionManager transactions;

    @Test
    void invalidationWaitsForOutputAndRejectsOldEpochAcrossInstances() throws Exception {
        long account = jdbc.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,'fixture','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid", "barrier");
        jdbc.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", account);
        long conversation = jdbc.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1) RETURNING id", Long.class, account);
        var executor = Executors.newFixedThreadPool(2);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var outputPid = new java.util.concurrent.atomic.AtomicInteger();
        var invalidationPid = new java.util.concurrent.atomic.AtomicInteger();
        var otherInstance = new MentorGenerationBarrier(jdbc, transactions);
        try {
            var output = executor.submit(() -> barrier.withCurrentEpoch(conversation, 0, () -> {
                outputPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                entered.countDown();
                if (!release.await(15, TimeUnit.SECONDS)) throw new AssertionError("output timed out");
            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var started = new CountDownLatch(1);
            var invalidation = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                invalidationPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                started.countDown();
                return otherInstance.invalidate(conversation);
            }));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            // Observe PostgreSQL reporting this exact reader as the writer's blocker.
            // A timeout on Future.get alone can pass if the writer has not run yet.
            boolean blocked = false;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline && !invalidation.isDone()) {
                blocked = Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class,
                        outputPid.get(), invalidationPid.get()));
                if (blocked) break;
                Thread.sleep(10);
            }
            assertThat(blocked).as("invalidation must wait for the output transaction's row lock").isTrue();
            release.countDown();
            assertThat(output.get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(invalidation.get(5, TimeUnit.SECONDS)).isEqualTo(1L);
            var called = new java.util.concurrent.atomic.AtomicBoolean();
            assertThat(barrier.withCurrentEpoch(conversation, 0, () -> called.set(true))).isFalse();
            assertThat(called).isFalse();
            assertThat(barrier.withCurrentEpoch(conversation, 1, () -> called.set(true))).isTrue();
            assertThat(called).isTrue();
        } finally {
            release.countDown();
            executor.shutdownNow();
            jdbc.update("DELETE FROM accounts WHERE id=?", account);
        }
    }

    @Test
    void rejectsStaleAttemptEvenWhenEpochIsUnchanged() throws Exception {
        long account = jdbc.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,'fixture','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid", "attempt");
        jdbc.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", account);
        long conversation = jdbc.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1) RETURNING id", Long.class, account);
        long turn = jdbc.queryForObject("INSERT INTO mentor_turns(conversation_id,request_id,student_message,status,attempt,lease_until) VALUES (?,?,'hello','STREAMING',1,now()+interval '1 minute') RETURNING id", Long.class, conversation, UUID.randomUUID());
        try {
            var called = new java.util.concurrent.atomic.AtomicBoolean();
            assertThat(barrier.withCurrentAttempt(conversation, turn, 1, 0, MentorTurnMapper.Status.STREAMING, () -> called.set(true))).isTrue();
            assertThat(called).isTrue();
            jdbc.update("UPDATE mentor_turns SET attempt=2 WHERE id=?", turn);
            called.set(false);
            assertThat(barrier.withCurrentAttempt(conversation, turn, 1, 0, MentorTurnMapper.Status.STREAMING, () -> called.set(true))).isFalse();
            assertThat(called).isFalse();
            assertThat(barrier.withCurrentAttempt(conversation, turn, 2, 0, MentorTurnMapper.Status.STREAMING, () -> called.set(true))).isTrue();
            jdbc.update("UPDATE mentor_turns SET status='INTERRUPTED',lease_until=NULL WHERE id=?", turn);
            called.set(false);
            assertThat(barrier.withCurrentAttempt(conversation, turn, 2, 0, MentorTurnMapper.Status.STREAMING, () -> called.set(true))).isFalse();
            assertThat(called).isFalse();
            jdbc.update("UPDATE mentor_turns SET status='COMPLETED',mentor_reply='done' WHERE id=?", turn);
            assertThat(barrier.withCurrentAttempt(conversation, turn, 2, 0, MentorTurnMapper.Status.STREAMING, () -> called.set(true))).isFalse();
            assertThat(barrier.withCurrentAttempt(conversation, turn, 2, 0, MentorTurnMapper.Status.COMPLETED, () -> called.set(true))).isTrue();
            assertThat(called).isTrue();
        } finally { jdbc.update("DELETE FROM accounts WHERE id=?", account); }
    }

    @Test
    void invalidationMustJoinTransactionAndRollsBackWithIt() {
        long account = jdbc.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,'fixture','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid", "barrier rollback");
        jdbc.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", account);
        long conversation = jdbc.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1) RETURNING id", Long.class, account);
        try {
            assertThatThrownBy(() -> barrier.invalidate(conversation)).isInstanceOf(IllegalStateException.class);
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                assertThat(barrier.invalidate(conversation)).isEqualTo(1L);
                status.setRollbackOnly();
            });
            assertThat(jdbc.queryForObject("SELECT generation_epoch FROM mentor_main_conversations WHERE id=?", Long.class, conversation)).isZero();
        } finally { jdbc.update("DELETE FROM accounts WHERE id=?", account); }
    }
}
