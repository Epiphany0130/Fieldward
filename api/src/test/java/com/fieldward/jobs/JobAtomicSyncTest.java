package com.fieldward.jobs;

import com.fieldward.PostgresIntegrationTest;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.*;

@Import(JobAtomicSyncTest.Config.class)
class JobAtomicSyncTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired JobSyncService service;
    @Autowired Fake source;
    @Autowired JobMapper mapper;
    @Autowired org.springframework.transaction.PlatformTransactionManager manager;
    @TestConfiguration static class Config { @Bean Fake source() { return new Fake(); } }
    static class Fake implements JobSource {
        volatile boolean invalid;
        volatile boolean databaseFailure;
        volatile boolean transactionDuringFetch;
        volatile boolean stallDuringFetch;
        final java.util.concurrent.CountDownLatch releaseStall = new java.util.concurrent.CountDownLatch(1);
        public String id() { return "atomic"; }
        public Set<String> allowedHosts() { return Set.of("example.com"); }
        public boolean authorized() { return true; }
        public SourceBatch fetchChanges(String cursor) {
            transactionDuringFetch = org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive();
            if (stallDuringFetch) while (releaseStall.getCount() > 0) try { releaseStall.await(); } catch (InterruptedException ignored) { }
            int next = cursor == null ? 1 : Integer.parseInt(cursor) + 1;
            if (databaseFailure) return new SourceBatch(String.valueOf(next), List.of(
                    new SourceJob("good", "Good", "raw", "https://example.com/good"),
                    new SourceJob("fail", "Fail", "raw", "https://example.com/fail")));
            return new SourceBatch(String.valueOf(next), invalid
                    ? List.of(new SourceJob("good","Good","full original","https://example.com/good"), new SourceJob("bad","Bad","raw","https://evil.invalid/bad"))
                    : List.of(new SourceJob("good","Good","full original","https://example.com/good")));
        }
    }
    @Test void springTransactionRollsBackInvalidBatchAndSerializesConcurrentSyncs() throws Exception {
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('atomic','atomic',true) ON CONFLICT (id) DO UPDATE SET authorized=true, cursor=null");
        assertThat(db.queryForObject("SELECT authorized FROM job_sources WHERE id='atomic'", Boolean.class)).isTrue();
        try {
            source.invalid = true;
            assertThatThrownBy(() -> service.sync("atomic")).isInstanceOf(IllegalStateException.class);
            assertThat(db.queryForObject("SELECT count(*) FROM jobs WHERE source_id='atomic'", Integer.class)).isZero();
            assertThat(db.queryForObject("SELECT cursor FROM job_sources WHERE id='atomic'", String.class)).isNull();
            source.invalid = false;
            service.sync("atomic");
            assertThat(source.transactionDuringFetch).isFalse();
            db.update("UPDATE job_sources SET cursor=null WHERE id='atomic'");
            var pool = Executors.newFixedThreadPool(2);
            try {
                var a = pool.submit(() -> service.sync("atomic")); var b = pool.submit(() -> service.sync("atomic"));
                a.get(); b.get();
            } finally { pool.shutdownNow(); }
            assertThat(db.queryForObject("SELECT cursor FROM job_sources WHERE id='atomic'", String.class)).isEqualTo("2");
            assertThat(db.queryForObject("SELECT count(*) FROM jobs WHERE source_id='atomic'", Integer.class)).isEqualTo(1);
        } finally {
            source.invalid = false;
            db.update("DELETE FROM job_versions WHERE job_id IN (SELECT id FROM jobs WHERE source_id='atomic')");
            db.update("DELETE FROM jobs WHERE source_id='atomic'"); db.update("DELETE FROM job_sources WHERE id='atomic'");
        }
    }
    @Test void manualSyncTimesOutAndDoesNotCommitWhenSourceSwallowsInterrupt() {
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('atomic','atomic',true) ON CONFLICT (id) DO UPDATE SET authorized=true, cursor=null");
        var manual = new JobSyncService(mapper, List.of(source), manager, java.time.Duration.ofMillis(100));
        source.stallDuringFetch = true;
        try {
            assertThatThrownBy(() -> manual.sync("atomic")).isInstanceOf(IllegalStateException.class);
            assertThat(db.queryForObject("SELECT count(*) FROM jobs WHERE source_id='atomic'", Integer.class)).isZero();
            assertThat(db.queryForObject("SELECT cursor FROM job_sources WHERE id='atomic'", String.class)).isNull();
        } finally { source.stallDuringFetch = false; source.releaseStall.countDown(); db.update("DELETE FROM job_sources WHERE id='atomic'"); }
    }
    @Test void expiredManualSyncDoesNotCommitAfterWaitingForSourceRow() throws Exception {
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('atomic','atomic',true) ON CONFLICT (id) DO UPDATE SET authorized=true, cursor=null");
        var locked = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        var holder = pool.submit(() -> new org.springframework.transaction.support.TransactionTemplate(manager).execute(status -> {
            db.queryForObject("SELECT id FROM job_sources WHERE id='atomic' FOR UPDATE", String.class);
            locked.countDown();
            try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return null;
        }));
        try {
            assertThat(locked.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var releaser = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
            try {
                releaser.schedule(release::countDown, 2, java.util.concurrent.TimeUnit.SECONDS);
                var manual = new JobSyncService(mapper, List.of(source), manager, java.time.Duration.ofMillis(100));
                long started = System.nanoTime();
                assertThatThrownBy(() -> manual.sync("atomic")).isInstanceOf(RuntimeException.class);
                assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(java.time.Duration.ofSeconds(1));
            } finally { releaser.shutdownNow(); release.countDown(); }
            holder.get();
            assertThat(db.queryForObject("SELECT count(*) FROM jobs WHERE source_id='atomic'", Integer.class)).isZero();
        } finally { release.countDown(); pool.shutdownNow(); db.update("DELETE FROM job_sources WHERE id='atomic'"); }
    }
    @Test void stuckFetchesCannotExhaustAnotherSourcesCapacity() throws Exception {
        var release = new java.util.concurrent.CountDownLatch(1);
        var entered = new java.util.concurrent.CountDownLatch(4);
        var sources = new java.util.ArrayList<JobSource>();
        for (int i = 0; i < 5; i++) {
            String id = "isolated-" + i;
            db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,?,true) ON CONFLICT(id) DO UPDATE SET authorized=true", id, id);
            boolean stalled = i < 4;
            sources.add(new JobSource() {
                public String id() { return id; }
                public boolean authorized() { return true; }
                public Set<String> allowedHosts() { return Set.of("example.com"); }
                public SourceBatch fetchChanges(String cursor) {
                    if (stalled) {
                        entered.countDown();
                        while (release.getCount() > 0) try { release.await(); } catch (InterruptedException ignored) { }
                    }
                    return new SourceBatch(null, List.of(new SourceJob("1", "Intern", "work", "https://example.com/1")));
                }
            });
        }
        var service = new JobSyncService(mapper, sources, manager, java.time.Duration.ofMillis(500));
        var callers = Executors.newFixedThreadPool(4);
        try {
            var calls = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 4; i++) { String id = "isolated-" + i; calls.add(callers.submit(() -> assertThatThrownBy(() -> service.sync(id)).isInstanceOf(IllegalStateException.class))); }
            assertThat(entered.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            for (var call : calls) call.get();
            assertThat(service.sync("isolated-4").received()).isEqualTo(1);
        } finally {
            release.countDown(); callers.shutdownNow();
            db.update("DELETE FROM job_versions WHERE job_id IN (SELECT id FROM jobs WHERE source_id LIKE 'isolated-%')");
            db.update("DELETE FROM jobs WHERE source_id LIKE 'isolated-%'");
            db.update("DELETE FROM job_sources WHERE id LIKE 'isolated-%'");
        }
    }
    @Test void springTransactionRollsBackWhenSecondDatabaseWriteFails() {
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('atomic','atomic',true) ON CONFLICT (id) DO UPDATE SET authorized=true, cursor=null");
        db.execute("CREATE FUNCTION test_fail_job_write() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.source_id = 'atomic' AND NEW.source_job_id = 'fail' THEN RAISE EXCEPTION 'injected failure'; END IF; RETURN NEW; END $$");
        db.execute("CREATE TRIGGER test_fail_job_write BEFORE INSERT ON jobs FOR EACH ROW EXECUTE FUNCTION test_fail_job_write()");
        try {
            source.databaseFailure = true;
            assertThatThrownBy(() -> service.sync("atomic")).isInstanceOf(RuntimeException.class);
            assertThat(db.queryForObject("SELECT count(*) FROM jobs WHERE source_id='atomic'", Integer.class)).isZero();
            assertThat(db.queryForObject("SELECT cursor FROM job_sources WHERE id='atomic'", String.class)).isNull();
        } finally {
            source.databaseFailure = false;
            db.execute("DROP TRIGGER test_fail_job_write ON jobs");
            db.execute("DROP FUNCTION test_fail_job_write()");
            db.update("DELETE FROM job_sources WHERE id='atomic'");
        }
    }
}
