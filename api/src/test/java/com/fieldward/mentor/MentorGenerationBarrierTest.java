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
    @Autowired MentorMemory memory;
    @Autowired MentorTurns turns;
    @Autowired MentorTurnMapper turnMapper;
    @Autowired CareerWrites careerWrites;
    @Autowired PlatformTransactionManager transactions;

    @Test
    void diagnosisFinishDoesNotHoldAssessmentWhileWaitingForConversation() throws Exception {
        long account = jdbc.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,'fixture','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid", "diagnosis lock order");
        jdbc.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", account);
        long conversation = jdbc.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1) RETURNING id", Long.class, account);
        var claim = careerWrites.claim(account, "java-backend", 1);
        var report = new CareerFit(null, new tools.jackson.databind.json.JsonMapper()).analyze(CareerCatalog.require("java-backend"), new CareerFit.Input("", null, false));
        var executor = Executors.newSingleThreadExecutor();
        try (var blocker = java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
            blocker.setAutoCommit(false);
            try (var lock = blocker.prepareStatement("SELECT id FROM mentor_main_conversations WHERE id=? FOR SHARE")) {
                lock.setLong(1, conversation); lock.executeQuery().close();
            }
            var pid = new java.util.concurrent.atomic.AtomicInteger();
            var started = new CountDownLatch(1);
            var future = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                pid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                started.countDown();
                careerWrites.finish(claim, report);
                return null;
            }));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            int holder;
            try (var query = blocker.prepareStatement("SELECT pg_backend_pid()" ); var rs = query.executeQuery()) { rs.next(); holder = rs.getInt(1); }
            assertBlockedBy(holder, pid.get());
            // Cleanup holds this conversation lock before updating the assessment.
            // If finish already owns the assessment row, cleanup and finish cycle.
            try (var probe = java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection();
                 var statement = probe.prepareStatement("SELECT id FROM career_assessments WHERE id=? FOR UPDATE NOWAIT")) {
                statement.setLong(1, claim.assessment().id());
                statement.executeQuery().close();
            }
            blocker.commit();
            future.get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
            jdbc.update("DELETE FROM accounts WHERE id=?", account);
        }
    }

    @Test
    void snapshotSeesWriterThatCommitsWhileItWaits() throws Exception {
        long account = jdbc.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,'fixture','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid", "writer first");
        jdbc.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", account);
        long conversation = jdbc.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1) RETURNING id", Long.class, account);
        var executor = Executors.newFixedThreadPool(2);
        var written = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var writerPid = new java.util.concurrent.atomic.AtomicInteger();
        var snapshotPid = new java.util.concurrent.atomic.AtomicInteger();
        try {
            var writer = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                memory.remember(account, "committed before snapshot");
                writerPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                written.countDown();
                try { if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("writer timed out"); }
                catch (InterruptedException error) { throw new RuntimeException(error); }
                return null;
            }));
            assertThat(written.await(5, TimeUnit.SECONDS)).isTrue();
            var started = new CountDownLatch(1);
            var snapshot = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                snapshotPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                started.countDown();
                barrier.lockForSnapshot(conversation);
                return jdbc.queryForObject("SELECT count(*) FROM mentor_memory_notes WHERE conversation_id=? AND body='committed before snapshot'", Integer.class, conversation);
            }));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertBlockedBy(writerPid.get(), snapshotPid.get());
            release.countDown();
            writer.get(5, TimeUnit.SECONDS);
            assertThat(snapshot.get(5, TimeUnit.SECONDS)).isEqualTo(1);
        } finally {
            release.countDown();
            executor.shutdownNow();
            jdbc.update("DELETE FROM accounts WHERE id=?", account);
        }
    }

    @Test
    void snapshotBlocksSameAccountFileButNotAnotherAccountsFile() throws Exception {
        long first = jdbc.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,'fixture','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid", "first");
        long second = jdbc.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,'fixture','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid", "second");
        for (long account : new long[] {first, second}) jdbc.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", account);
        long conversation = jdbc.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1) RETURNING id", Long.class, first);
        jdbc.update("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1)", second);
        var executor = Executors.newFixedThreadPool(3);
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holderPid = new java.util.concurrent.atomic.AtomicInteger();
        var writerPid = new java.util.concurrent.atomic.AtomicInteger();
        var started = new CountDownLatch(1);
        var file = new com.fieldward.resume.ResumeUpload("test.pdf", "application/pdf", "a".repeat(64), "text", new byte[] {1});
        try {
            var snapshot = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                barrier.lockForSnapshot(conversation);
                holderPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                locked.countDown();
                try { if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("snapshot timed out"); }
                catch (InterruptedException error) { throw new RuntimeException(error); }
                return null;
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            var same = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                writerPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                started.countDown();
                return memory.addFile(first, UUID.randomUUID().toString(), file);
            }));
            var other = executor.submit(() -> memory.addFile(second, UUID.randomUUID().toString(), file));
            assertThat(other.get(5, TimeUnit.SECONDS)).isNotNull();
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertBlockedBy(holderPid.get(), writerPid.get());
            release.countDown();
            snapshot.get(5, TimeUnit.SECONDS);
            assertThat(same.get(5, TimeUnit.SECONDS)).isNotNull();
        } finally {
            release.countDown();
            executor.shutdownNow();
            jdbc.update("DELETE FROM accounts WHERE id IN (?,?)", first, second);
        }
    }

    private void assertBlockedBy(int holder, int waiter) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class, holder, waiter))) return;
            Thread.sleep(10);
        }
        fail("Expected PostgreSQL backend " + waiter + " to be blocked by " + holder);
    }

    @Test
    void anotherInstanceSnapshotExcludesCompletionAndInterruption() throws Exception {
        long account = jdbc.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,'fixture','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid", "turn writers");
        jdbc.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", account);
        long conversation = jdbc.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1) RETURNING id", Long.class, account);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var turn = turnMapper.start(conversation, null, UUID.randomUUID().toString(), "hello", 75);
            jdbc.update("UPDATE credit_accounts SET balance=1000 WHERE account_id=?", account);
            jdbc.update("INSERT INTO credit_reservations(request_id,account_id,stage,max_points,status) VALUES (?,?, 'FREE',1,'ACTIVE')", "mentor:"+turn.id()+":"+turn.attempt(), account);
            for (boolean completion : new boolean[] {true, false}) {
                var current = turn;
                var locked = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                var holderPid = new java.util.concurrent.atomic.AtomicInteger();
                var writerPid = new java.util.concurrent.atomic.AtomicInteger();
                var started = new CountDownLatch(1);
                var anotherInstance = new MentorGenerationBarrier(jdbc, transactions);
                try {
                    var snapshot = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                        anotherInstance.lockForSnapshot(conversation);
                        holderPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                        locked.countDown();
                        try { if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("snapshot timed out"); }
                        catch (InterruptedException error) { throw new RuntimeException(error); }
                        return jdbc.queryForObject("SELECT status FROM mentor_turns WHERE id=?", String.class, current.id());
                    }));
                    assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
                    var writer = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                        writerPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                        started.countDown();
                        if (completion) turns.complete(current, "reply", java.util.List.of());
                        else turns.interrupt(current);
                        return null;
                    }));
                    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                    assertBlockedBy(holderPid.get(), writerPid.get());
                    release.countDown();
                    assertThat(snapshot.get(5, TimeUnit.SECONDS)).isEqualTo("STREAMING");
                    writer.get(5, TimeUnit.SECONDS);
                    assertThat(jdbc.queryForObject("SELECT status FROM mentor_turns WHERE id=?", String.class, current.id())).isEqualTo(completion ? "COMPLETED" : "INTERRUPTED");
                } finally { release.countDown(); }
                if (completion) turn = turnMapper.start(conversation, null, UUID.randomUUID().toString(), "next", 75);
            }
        } finally {
            executor.shutdownNow();
            jdbc.update("DELETE FROM accounts WHERE id=?", account);
        }
    }

    @Test
    void snapshotBarrierBlocksNewReadersAndNoteWriters() throws Exception {
        long account = jdbc.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,'fixture','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid", "snapshot barrier");
        jdbc.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", account);
        long conversation = jdbc.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1) RETURNING id", Long.class, account);
        var executor = Executors.newFixedThreadPool(3);
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            var confirmation = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                barrier.lockForSnapshot(conversation);
                locked.countDown();
                try { if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("barrier timed out"); }
                catch (InterruptedException error) { throw new RuntimeException(error); }
                return barrier.invalidate(conversation);
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            var reader = executor.submit(() -> barrier.withCurrentEpoch(conversation, 0, () -> {}));
            var note = executor.submit(() -> memory.remember(account, "a new note"));
            assertThatThrownBy(() -> reader.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(java.util.concurrent.TimeoutException.class);
            assertThatThrownBy(() -> note.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(java.util.concurrent.TimeoutException.class);
            release.countDown();
            assertThat(confirmation.get(5, TimeUnit.SECONDS)).isEqualTo(1L);
            assertThat(reader.get(5, TimeUnit.SECONDS)).isFalse();
            note.get(5, TimeUnit.SECONDS);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_memory_notes WHERE conversation_id=? AND body='a new note'", Integer.class, conversation)).isEqualTo(1);
            assertThatThrownBy(() -> barrier.lockForSnapshot(conversation)).isInstanceOf(IllegalStateException.class);
            var repeatable = new TransactionTemplate(transactions);
            repeatable.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
            assertThatThrownBy(() -> repeatable.execute(status -> { barrier.lockForSnapshot(conversation); return null; }))
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            release.countDown();
            executor.shutdownNow();
            jdbc.update("DELETE FROM accounts WHERE id=?", account);
        }
    }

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
