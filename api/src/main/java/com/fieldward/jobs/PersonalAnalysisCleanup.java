package com.fieldward.jobs;

import com.fieldward.credits.CreditService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Recovers expired personal holds independently of account activity and model availability. */
@Component
class PersonalAnalysisCleanup {
    private final JdbcTemplate db;
    private final CreditService credits;
    private final TransactionTemplate tx;
    private final java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        var thread=new Thread(r,"personal-analysis-cleanup"); thread.setDaemon(true); return thread;
    });
    private final java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean();
    PersonalAnalysisCleanup(JdbcTemplate db, CreditService credits, TransactionTemplate tx) { this.db=db; this.credits=credits; this.tx=tx; }
    @Scheduled(fixedDelayString="${fieldward.jobs.personal-analysis-cleanup-interval-ms:30000}", initialDelayString="${fieldward.jobs.personal-analysis-cleanup-initial-delay-ms:30000}")
    void process() {
        if (!running.compareAndSet(false,true)) return;
        try { executor.execute(() -> { try { recoverExpired(); } finally { running.set(false); } }); }
        catch (java.util.concurrent.RejectedExecutionException stopped) { running.set(false); }
    }
    @jakarta.annotation.PreDestroy
    void destroy() {
        executor.shutdownNow();
        try { executor.awaitTermination(2,java.util.concurrent.TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
    void recoverExpired() {
        var accounts=db.queryForList("SELECT DISTINCT account_id FROM personal_job_analyses WHERE status='PROCESSING' AND lease_until<=now() ORDER BY account_id LIMIT 100",Long.class);
        for (long account: accounts) {
            if (Thread.currentThread().isInterrupted()) return;
            try { tx.executeWithoutResult(status -> recover(account)); }
            catch (org.springframework.dao.DataAccessException deferred) { /* Retry on the next pass. */ }
        }
    }
    private void recover(long account) {
        db.execute("SET LOCAL lock_timeout = '2s'");
        db.queryForObject("SELECT id FROM accounts WHERE id=? FOR NO KEY UPDATE",Long.class,account);
        db.queryForObject("SELECT balance FROM credit_accounts WHERE account_id=? FOR UPDATE",Long.class,account);
        var tokens=db.query("SELECT claim_id FROM personal_job_analyses WHERE account_id=? AND status='PROCESSING' AND lease_until<=now() FOR UPDATE",(r,n)->r.getObject(1,java.util.UUID.class),account);
        db.update("UPDATE personal_job_analyses SET status='FAILED',claim_id=NULL,lease_until=NULL,updated_at=now() WHERE account_id=? AND status='PROCESSING' AND lease_until<=now()",account);
        for (var token:tokens) credits.releaseIfPresent("job-analysis:"+token);
    }
}
