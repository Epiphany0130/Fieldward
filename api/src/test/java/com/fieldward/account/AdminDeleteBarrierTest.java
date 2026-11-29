package com.fieldward.account;

import com.fieldward.PostgresIntegrationTest;
import com.fieldward.mentor.ForgetSourceBarrier;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;

class AdminDeleteBarrierTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired AccountMapper accounts;
    @Autowired AdminController admin;
    @Autowired ForgetSourceBarrier barrier;
    @Autowired TransactionTemplate tx;
    @Test void deletionWaitsBeforeTakingAccountLocks() throws Exception {
        long operator = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,'x','ADMIN') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid", "admin");
        long target = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,'x','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid", "student");
        var principal = new AccountPrincipal(accounts.findById(operator));
        var pool = Executors.newFixedThreadPool(2);
        var locked = new CountDownLatch(1); var release = new CountDownLatch(1);
        var ownerPid = new AtomicInteger(); var deletePid = new AtomicInteger();
        try {
            var holding = pool.submit(() -> tx.executeWithoutResult(s -> {
                barrier.lock(target); ownerPid.set(db.queryForObject("SELECT pg_backend_pid()", Integer.class)); locked.countDown();
                try { release.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
                db.queryForList("SELECT id FROM accounts WHERE id=? FOR UPDATE", target);
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            var deleting = pool.submit(() -> tx.executeWithoutResult(s -> { deletePid.set(db.queryForObject("SELECT pg_backend_pid()", Integer.class)); admin.delete(principal, target); }));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5); boolean blocked = false;
            while (System.nanoTime() < deadline && !blocked) {
                if (deletePid.get() != 0) blocked = Boolean.TRUE.equals(db.queryForObject("SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class, ownerPid.get(), deletePid.get()));
                if (!blocked) Thread.sleep(10);
            }
            assertThat(blocked).isTrue();
            release.countDown(); holding.get(5, TimeUnit.SECONDS); deleting.get(5, TimeUnit.SECONDS);
            assertThat(db.queryForObject("SELECT count(*) FROM accounts WHERE id=?", Integer.class, target)).isZero();
        } finally { release.countDown(); pool.shutdownNow(); db.update("DELETE FROM accounts WHERE id IN (?,?)", target, operator); }
    }
}
