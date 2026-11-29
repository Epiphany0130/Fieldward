package com.fieldward.jobs;

import com.fieldward.mentor.MentorModel;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Rotates fairly over accounts and current jobs, with progress shared between instances. */
@Component
class PersonalJobAnalysisWorker {
    private static final org.slf4j.Logger log = LoggerFactory.getLogger(PersonalJobAnalysisWorker.class);
    private final JdbcTemplate db;
    private final PersonalJobAnalysisService service;
    private final MentorModel model;
    private final TransactionTemplate tx;
    private final boolean enabled;
    private final java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        var thread = new Thread(r, "personal-job-analysis");
        thread.setDaemon(true);
        return thread;
    });
    private final java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean();

    PersonalJobAnalysisWorker(JdbcTemplate db, PersonalJobAnalysisService service, MentorModel model, TransactionTemplate tx,
            @Value("${fieldward.jobs.personal-analysis-enabled:true}") boolean enabled) {
        this.db=db; this.service=service; this.model=model; this.tx=tx; this.enabled=enabled;
    }
    @Scheduled(fixedDelayString="${fieldward.jobs.personal-analysis-interval-ms:5000}", initialDelayString="${fieldward.jobs.personal-analysis-initial-delay-ms:60000}")
    void process() {
        if (!enabled || !model.available() || !running.compareAndSet(false, true)) return;
        try { executor.execute(() -> { try { runBatch(); } finally { running.set(false); } }); }
        catch (java.util.concurrent.RejectedExecutionException stopped) { running.set(false); }
    }
    @jakarta.annotation.PreDestroy
    void destroy() {
        executor.shutdownNow();
        try { executor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
    private void runBatch() {
        var cycle = new ScanCycle();
        for (int i=0;i<100 && !Thread.currentThread().isInterrupted();i++) {
            var candidate=tx.execute(status -> next());
            if (candidate == null) return;
            var decision=cycle.observe(candidate[0],candidate[1]);
            if (decision == ScanDecision.STOP) return;
            if (decision == ScanDecision.SKIP) continue;
            try { service.analyze(candidate[0], candidate[1]); }
            catch (org.springframework.web.server.ResponseStatusException expected) { log.debug("Automatic job analysis deferred: {}", expected.getReason()); }
            catch (Exception error) {
                if (error instanceof InterruptedException || Thread.currentThread().isInterrupted()) { Thread.currentThread().interrupt(); return; }
                log.warn("Automatic job analysis failed",error);
            }
        }
    }
    enum ScanDecision { PROCESS, SKIP, STOP }
    static final class ScanCycle {
        private final java.util.Set<Long> accounts = new java.util.HashSet<>();
        private final java.util.Set<String> pairs = new java.util.HashSet<>();
        private int repeats;
        ScanDecision observe(long account,long version) {
            accounts.add(account);
            if (pairs.add(account+":"+version)) { repeats=0; return ScanDecision.PROCESS; }
            return ++repeats >= accounts.size() ? ScanDecision.STOP : ScanDecision.SKIP;
        }
    }
    private long[] next() {
        Long last=db.queryForObject("SELECT last_account FROM personal_analysis_scan_cursor WHERE id=true FOR UPDATE",Long.class);
        var accounts=db.query("""
            SELECT a.id FROM accounts a WHERE a.enabled AND a.role='STUDENT' AND EXISTS (SELECT 1 FROM diagnosis_reports d WHERE d.account_id=a.id)
            ORDER BY CASE WHEN a.id>? THEN 0 ELSE 1 END, a.id LIMIT 1
            """,(r,n)->r.getLong(1),last);
        if (accounts.isEmpty()) return null;
        long account=accounts.getFirst();
        var versions=db.query("""
            SELECT v.id FROM jobs j JOIN job_sources s ON s.id=j.source_id AND s.authorized
            JOIN job_versions v ON v.id=(SELECT max(v2.id) FROM job_versions v2 WHERE v2.job_id=j.id)
            WHERE j.status='ACTIVE'
            ORDER BY CASE WHEN v.id>COALESCE((SELECT last_version FROM personal_analysis_account_cursor WHERE account_id=?),0) THEN 0 ELSE 1 END, v.id LIMIT 1
            """,(r,n)->r.getLong(1),account);
        if (versions.isEmpty()) return null;
        long version=versions.getFirst();
        db.update("UPDATE personal_analysis_scan_cursor SET last_account=? WHERE id=true",account);
        db.update("INSERT INTO personal_analysis_account_cursor(account_id,last_version) VALUES (?,?) ON CONFLICT(account_id) DO UPDATE SET last_version=EXCLUDED.last_version",account,version);
        return new long[]{account,version};
    }
}
