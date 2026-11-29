package com.fieldward.resume;

import com.fieldward.PostgresIntegrationTest;
import com.fieldward.mentor.ForgetSourceBarrier;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;

class ResumeOcrBarrierTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired ResumeOcrJobs jobs;
    @Autowired ForgetSourceBarrier barrier;
    @Autowired TransactionTemplate tx;

    private long account() {
        long id = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,'x','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid", "ocr");
        db.update("INSERT INTO resume_uploads(account_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes) VALUES (?,?,'scan.pdf','application/pdf',?,'',?)", id, UUID.randomUUID(), "a".repeat(64), new byte[]{1});
        return id;
    }

    @Test void staleClaimCannotSettleRecreatedJob() {
        long id = account();
        try {
            var old = jobs.claim();
            assertThat(old).isNotNull();
            db.update("DELETE FROM mentor_document_ocr WHERE account_id=?", id);
            var current = jobs.claim();
            assertThat(current).isNotNull();
            jobs.settle(old, "READY", "stale");
            assertThat(db.queryForObject("SELECT status FROM mentor_document_ocr WHERE account_id=?", String.class, id)).isEqualTo("PROCESSING");
            jobs.settle(current, "READY", "current");
            assertThat(db.queryForObject("SELECT body FROM mentor_document_ocr WHERE account_id=?", String.class, id)).isEqualTo("current");
        } finally { db.update("DELETE FROM accounts WHERE id=?", id); }
    }

    @Test void busyAccountDoesNotBlockOtherClaimsOrExpireItsJob() throws Exception {
        long blocked = account(), ready = account();
        db.update("INSERT INTO mentor_document_ocr(account_id,sha256,status,attempt,available_at) VALUES (?,?,'PROCESSING',3,now()-interval '1 minute')", blocked, "a".repeat(64));
        var pool = Executors.newSingleThreadExecutor();
        var locked = new CountDownLatch(1); var release = new CountDownLatch(1);
        try {
            var holding = pool.submit(() -> tx.executeWithoutResult(s -> { barrier.lock(blocked); locked.countDown(); try { release.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); } }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(jobs.claim().accountId()).isEqualTo(ready);
            assertThat(db.queryForObject("SELECT status FROM mentor_document_ocr WHERE account_id=?", String.class, blocked)).isEqualTo("PROCESSING");
            release.countDown(); holding.get(5, TimeUnit.SECONDS);
            jobs.claim();
            assertThat(db.queryForObject("SELECT status FROM mentor_document_ocr WHERE account_id=?", String.class, blocked)).isEqualTo("FAILED");
        } finally { release.countDown(); pool.shutdownNow(); db.update("DELETE FROM accounts WHERE id IN (?,?)", blocked, ready); }
    }
    @Test void settlementWaitsForSnapshotBarrier() throws Exception {
        long id = account();
        var job = jobs.claim();
        var pool = Executors.newFixedThreadPool(2);
        var locked = new CountDownLatch(1); var release = new CountDownLatch(1);
        var ownerPid = new java.util.concurrent.atomic.AtomicInteger();
        var settlerPid = new java.util.concurrent.atomic.AtomicInteger();
        try {
            var holding = pool.submit(() -> tx.executeWithoutResult(s -> {
                barrier.lock(id);
                ownerPid.set(db.queryForObject("SELECT pg_backend_pid()", Integer.class));
                locked.countDown();
                try { release.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            var settling = pool.submit(() -> tx.executeWithoutResult(s -> {
                settlerPid.set(db.queryForObject("SELECT pg_backend_pid()", Integer.class));
                jobs.settle(job, "READY", "result");
            }));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            boolean blocked = false;
            while (System.nanoTime() < deadline && !blocked) {
                if (settlerPid.get() != 0) blocked = Boolean.TRUE.equals(db.queryForObject("SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class, ownerPid.get(), settlerPid.get()));
                if (!blocked) Thread.sleep(10);
            }
            assertThat(blocked).isTrue();
            release.countDown(); holding.get(5, TimeUnit.SECONDS); settling.get(5, TimeUnit.SECONDS);
            assertThat(db.queryForObject("SELECT body FROM mentor_document_ocr WHERE account_id=?", String.class, id)).isEqualTo("result");
        } finally { release.countDown(); pool.shutdownNow(); db.update("DELETE FROM accounts WHERE id=?", id); }
    }

    @Test void oldestEligibleRetryPrecedesNewScans() {
        long fresh = account(), retry = account();
        try {
            db.update("INSERT INTO mentor_document_ocr(account_id,sha256,status,attempt,available_at) VALUES (?,?,'RETRY',1,now()-interval '1 hour')", retry, "a".repeat(64));
            assertThat(jobs.claim().accountId()).isEqualTo(retry);
        } finally { db.update("DELETE FROM accounts WHERE id IN (?,?)", fresh, retry); }
    }

    @Test void expiryWorkIsBoundedPerClaim() {
        long id = account();
        try {
            db.update("INSERT INTO mentor_document_ocr(account_id,sha256,status,attempt,available_at) SELECT ?, lpad(to_hex(n),64,'0'),'PROCESSING',3,now()-interval '1 minute' FROM generate_series(1,101) n", id);
            assertThat(jobs.claim()).isNull();
            assertThat(db.queryForObject("SELECT count(*) FROM mentor_document_ocr WHERE account_id=? AND status='PROCESSING'", Integer.class, id)).isEqualTo(1);
        } finally { db.update("DELETE FROM accounts WHERE id=?", id); }
    }

    @Test void claimSkipsAccountBeingDeletedAndDoesNotRecreateItsJob() throws Exception {
        long target = account();
        var pool = Executors.newSingleThreadExecutor();
        var locked = new CountDownLatch(1); var release = new CountDownLatch(1);
        try {
            var deleting = pool.submit(() -> tx.executeWithoutResult(s -> {
                barrier.lock(target); locked.countDown();
                try { release.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
                db.update("DELETE FROM accounts WHERE id=?", target);
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(jobs.claim()).isNull();
            release.countDown(); deleting.get(5, TimeUnit.SECONDS);
            assertThat(jobs.claim()).isNull();
            assertThat(db.queryForObject("SELECT count(*) FROM mentor_document_ocr WHERE account_id=?", Integer.class, target)).isZero();
        } finally { release.countDown(); pool.shutdownNow(); db.update("DELETE FROM accounts WHERE id=?", target); }
    }

    @Test void oldestUnclaimedScanPrecedesNewerLowerAccount() {
        long newer = account(), older = account();
        try {
            db.update("UPDATE resume_uploads SET created_at=now()-interval '1 hour' WHERE account_id=?", older);
            assertThat(jobs.claim().accountId()).isEqualTo(older);
        } finally { db.update("DELETE FROM accounts WHERE id IN (?,?)", newer, older); }
    }

}
