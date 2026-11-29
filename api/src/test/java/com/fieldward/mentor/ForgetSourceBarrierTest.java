package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;

class ForgetSourceBarrierTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired MentorGenerationBarrier snapshot;
    @Autowired ForgetSourceBarrier source;
    @Autowired PlatformTransactionManager transactions;

    @Test
    void snapshotWaitsForAnInFlightSourceWriter() throws Exception {
        long account = jdbc.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,'fixture','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid", "source barrier");
        jdbc.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", account);
        long conversation = jdbc.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1) RETURNING id", Long.class, account);
        var executor = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var writerPid = new AtomicInteger();
        var snapshotPid = new AtomicInteger();
        try {
            var writer = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                source.lock(account);
                writerPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                ready.countDown();
                try { if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("writer timed out"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
                jdbc.update("UPDATE resume_versions SET content=CAST('{\"name\":\"committed\"}' AS jsonb) WHERE account_id=? AND version=1", account);
                return null;
            }));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            var started = new CountDownLatch(1);
            var reader = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                snapshotPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                started.countDown();
                snapshot.lockForSnapshot(conversation);
                return jdbc.queryForObject("SELECT content->>'name' FROM resume_versions WHERE account_id=? AND version=1", String.class, account);
            }));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            boolean blocked = false;
            while (System.nanoTime() < deadline && !blocked) {
                blocked = Boolean.TRUE.equals(jdbc.queryForObject("SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class, writerPid.get(), snapshotPid.get()));
                if (!blocked) Thread.sleep(10);
            }
            assertThat(blocked).isTrue();
            release.countDown();
            writer.get(5, TimeUnit.SECONDS);
            assertThat(reader.get(5, TimeUnit.SECONDS)).isEqualTo("committed");
        } finally {
            release.countDown();
            executor.shutdownNow();
            jdbc.update("DELETE FROM accounts WHERE id=?", account);
        }
    }
}
