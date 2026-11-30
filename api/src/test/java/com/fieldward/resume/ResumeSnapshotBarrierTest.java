package com.fieldward.resume;

import com.fieldward.PostgresIntegrationTest;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.assertThat;

class ResumeSnapshotBarrierTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired ResumeSubmissions submissions;
    @Autowired ResumeUpdateService updates;
    @Autowired ResumeDraftController controller;
    @Autowired ResumeEvidenceWorker worker;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

    @Test
    void submittingAfterLastResumeWasDeletedReusesConversation() {
        long owner = account();
        long conversation = conversation(owner);
        jdbc.update("DELETE FROM resume_versions WHERE account_id=?", owner);
        var submission = submissions.submitUpload(owner, UUID.randomUUID().toString(), upload());
        assertThat(submission.version()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT id FROM mentor_main_conversations WHERE account_id=?", Long.class, owner)).isEqualTo(conversation);
        assertThat(jdbc.queryForObject("SELECT first_resume_version FROM mentor_main_conversations WHERE id=?", Long.class, conversation)).isNull();
    }

    @Test
    void deletingHighestResumeDoesNotReuseItsVersion() {
        long owner = account();
        conversation(owner);
        assertThat(submissions.submitUpload(owner, UUID.randomUUID().toString(), upload()).version()).isEqualTo(2);
        jdbc.update("DELETE FROM resume_versions WHERE account_id=? AND version=2", owner);
        assertThat(submissions.submitUpload(owner, UUID.randomUUID().toString(), upload()).version()).isEqualTo(3);
    }

    @Test
    void concurrentResubmissionsAllocateDistinctVersions() throws Exception {
        long owner = account();
        conversation(owner);
        jdbc.update("DELETE FROM resume_versions WHERE account_id=?", owner);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var start = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.Callable<Long> submit = () -> { start.await(); return submissions.submitUpload(owner, UUID.randomUUID().toString(), upload()).version(); };
            var one = pool.submit(submit); var two = pool.submit(submit);
            start.countDown();
            assertThat(java.util.Set.of(one.get(5, TimeUnit.SECONDS), two.get(5, TimeUnit.SECONDS))).containsExactlyInAnyOrder(2L, 3L);
        } finally { pool.shutdownNow(); }
    }

    @Test
    void migrationSeedsHighWaterFromSurvivingAndOrphanedReferences() throws Exception {
        try (var connection = java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
            connection.setAutoCommit(false);
            try (var sql = connection.createStatement()) {
                sql.execute("CREATE SCHEMA resume_high_water_migration_test");
                sql.execute("SET LOCAL search_path TO resume_high_water_migration_test");
                sql.execute("CREATE TABLE accounts (id bigint PRIMARY KEY)");
                sql.execute("CREATE TABLE resume_versions (account_id bigint NOT NULL, version bigint NOT NULL, PRIMARY KEY(account_id,version))");
                sql.execute("CREATE TABLE mentor_main_conversations (id bigint PRIMARY KEY, account_id bigint NOT NULL, first_resume_version bigint NOT NULL, FOREIGN KEY(account_id,first_resume_version) REFERENCES resume_versions(account_id,version) ON DELETE CASCADE)");
                sql.execute("CREATE TABLE mentor_generation_sources (conversation_id bigint NOT NULL, source_type text NOT NULL, source_id text NOT NULL)");
                sql.execute("CREATE TABLE personal_job_analyses (account_id bigint NOT NULL, resume_version bigint NOT NULL)");
                sql.execute("INSERT INTO accounts VALUES (1),(2)");
                sql.execute("INSERT INTO resume_versions VALUES (1,1),(2,5)");
                sql.execute("INSERT INTO mentor_main_conversations VALUES (10,1,1)");
                sql.execute("INSERT INTO mentor_generation_sources VALUES (10,'RESUME','12')");
                sql.execute("INSERT INTO personal_job_analyses VALUES (1,8),(2,9)");
                try (var stream = java.util.Objects.requireNonNull(getClass().getResourceAsStream("/db/migration/V36__preserve_conversation_when_first_resume_deleted.sql"))) {
                    sql.execute(new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                }
                try (var rows = sql.executeQuery("SELECT id,resume_version_high_water FROM accounts ORDER BY id")) {
                    rows.next(); assertThat(rows.getLong(2)).isEqualTo(12);
                    rows.next(); assertThat(rows.getLong(2)).isEqualTo(9);
                }
                sql.execute("DELETE FROM resume_versions WHERE account_id=1");
                try (var rows = sql.executeQuery("SELECT resume_version_high_water FROM accounts WHERE id=1")) {
                    rows.next(); assertThat(rows.getLong(1)).isEqualTo(12);
                }
            } finally { connection.rollback(); }
        }
    }

    @Test
    void snapshotBlocksUploadForItsAccountButNotAnother() throws Exception {
        long first = account(), second = account();
        long conversation = conversation(first);
        conversation(second);
        var executor = Executors.newFixedThreadPool(2);
        try (var blocker = java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
            blocker.setAutoCommit(false);
            try (var source = blocker.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended('fieldward-forget-source:' || CAST(? AS text), 0))")) {
                source.setLong(1, first); source.executeQuery().close();
            }
            try (var lock = blocker.prepareStatement("SELECT id FROM mentor_main_conversations WHERE id=? FOR UPDATE")) {
                lock.setLong(1, conversation); lock.executeQuery().close();
            }
            int holder;
            try (var query = blocker.prepareStatement("SELECT pg_backend_pid()"); var rs = query.executeQuery()) { rs.next(); holder = rs.getInt(1); }
            var started = new java.util.concurrent.CountDownLatch(1);
            var pid = new java.util.concurrent.atomic.AtomicInteger();
            var waiting = executor.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactions).execute(status -> {
                pid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                started.countDown();
                return submissions.submitUpload(first, UUID.randomUUID().toString(), upload());
            }));
            var independent = executor.submit(() -> submissions.submitUpload(second, UUID.randomUUID().toString(), upload()));
            assertThat(independent.get(5, TimeUnit.SECONDS).version()).isEqualTo(2);
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            boolean blocked = false;
            while (System.nanoTime() < deadline && !blocked) {
                blocked = Boolean.TRUE.equals(jdbc.queryForObject("SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class, holder, pid.get()));
                if (!blocked) Thread.sleep(10);
            }
            assertThat(blocked).as("upload is blocked by the snapshot transaction").isTrue();
            blocker.commit();
            assertThat(waiting.get(5, TimeUnit.SECONDS).version()).isEqualTo(2);
        } finally {
            executor.shutdownNow();
            jdbc.update("DELETE FROM accounts WHERE id IN (?,?)", first, second);
        }
    }

    @Test
    void snapshotBlocksDraftAndVersionUpdatesBeforeTheyReadSources() throws Exception {
        long account = account();
        conversation(account);
        var principal = org.mockito.Mockito.mock(com.fieldward.account.AccountPrincipal.class);
        org.mockito.Mockito.when(principal.accountId()).thenReturn(account);
        var operations = java.util.List.<Runnable>of(
                () -> controller.save(principal, new ResumeDraftController.DraftSave(Long.toString(account), 0L, ResumeDraftContent.empty())),
                () -> updates.convertUpload(account, 999, 1, 0),
                () -> updates.restore(account, 999, 1, 0),
                () -> updates.applyEvidence(account, 1, 999, UUID.randomUUID().toString()));
        var executor = Executors.newSingleThreadExecutor();
        try {
            for (Runnable operation : operations) {
                try (var blocker = java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
                    blocker.setAutoCommit(false);
                    try (var lock = blocker.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended('fieldward-forget-source:' || CAST(? AS text), 0))")) {
                        lock.setLong(1, account); lock.executeQuery().close();
                    }
                    int holder;
                    try (var query = blocker.prepareStatement("SELECT pg_backend_pid()"); var rs = query.executeQuery()) { rs.next(); holder = rs.getInt(1); }
                    var pid = new java.util.concurrent.atomic.AtomicInteger();
                    var started = new java.util.concurrent.CountDownLatch(1);
                    var future = executor.submit(() -> {
                        try {
                            new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(status -> {
                                pid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                                started.countDown();
                                operation.run();
                            });
                        } catch (org.springframework.web.server.ResponseStatusException expected) {
                            // Invalid source IDs ensure the operation returns after acquiring the lock.
                        }
                    });
                    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    boolean blocked = false;
                    while (System.nanoTime() < deadline && !blocked) {
                        blocked = Boolean.TRUE.equals(jdbc.queryForObject("SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class, holder, pid.get()));
                        if (!blocked) Thread.sleep(10);
                    }
                    assertThat(blocked).as("source mutation waits for snapshot").isTrue();
                    blocker.commit();
                    future.get(5, TimeUnit.SECONDS);
                }
            }
        } finally {
            executor.shutdownNow();
            jdbc.update("DELETE FROM accounts WHERE id=?", account);
        }
    }

    @Test
    void evidenceWorkerSkipsAnAccountWithAnActiveSnapshot() throws Exception {
        long blocked = account(), ready = account();
        String content = "{\"profile\":{\"name\":\"A\",\"email\":\"\",\"phone\":\"\"},\"education\":{\"school\":\"School\",\"major\":\"\",\"degree\":\"\",\"graduation\":\"\"},\"experiences\":[],\"skills\":[]}";
        try {
            for (long account : new long[]{blocked, ready}) {
                jdbc.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,?::jsonb)", account, content);
                long evidence = jdbc.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING',?,'PASSED') RETURNING id", Long.class, account, UUID.randomUUID().toString());
                jdbc.update("INSERT INTO resume_evidence_outbox(account_id,evidence_id,next_attempt_at) VALUES (?,?,now()-interval '1 minute')", account, evidence);
            }
            // More than one page of earlier work for the blocked account must not
            // prevent another account from making progress.
            jdbc.update("WITH added AS (INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) SELECT ?,'sql','LEARNING','blocked-page-' || n,'PASSED' FROM generate_series(1,105) n RETURNING id) INSERT INTO resume_evidence_outbox(account_id,evidence_id,next_attempt_at) SELECT ?,id,now()-interval '2 minutes' FROM added", blocked, blocked);
            // Ensure the blocked account is the first candidate.
            jdbc.update("UPDATE resume_evidence_outbox SET next_attempt_at=now()-interval '2 minutes' WHERE account_id=?", blocked);
            try (var snapshot = java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
                snapshot.setAutoCommit(false);
                try (var lock = snapshot.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended('fieldward-forget-source:' || CAST(? AS text), 0))")) {
                    lock.setLong(1, blocked); lock.executeQuery().close();
                }
                var pool = Executors.newSingleThreadExecutor();
                try {
                    pool.submit(() -> worker.process()).get(5, TimeUnit.SECONDS);
                    assertThat(jdbc.queryForObject("SELECT bool_and(completed_at IS NULL) FROM resume_evidence_outbox WHERE account_id=?", Boolean.class, blocked)).isTrue();
                    assertThat(jdbc.queryForObject("SELECT completed_at IS NOT NULL FROM resume_evidence_outbox WHERE account_id=?", Boolean.class, ready)).isTrue();
                } finally { pool.shutdownNow(); }
                snapshot.commit();
            }
        } finally { jdbc.update("DELETE FROM accounts WHERE id IN (?,?)", blocked, ready); }
    }

    @Test
    void evidenceWorkerContinuesPastLockedCandidateForSameAccount() throws Exception {
        long account = account();
        String content = "{\"profile\":{\"name\":\"A\",\"email\":\"\",\"phone\":\"\"},\"education\":{\"school\":\"School\",\"major\":\"\",\"degree\":\"\",\"graduation\":\"\"},\"experiences\":[],\"skills\":[]}";
        try {
            jdbc.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,?::jsonb)", account, content);
            long first = jdbc.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING','locked','PASSED') RETURNING id", Long.class, account);
            long second = jdbc.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING','available','PASSED') RETURNING id", Long.class, account);
            jdbc.update("INSERT INTO resume_evidence_outbox(account_id,evidence_id,next_attempt_at) VALUES (?,?,now()-interval '2 minutes'),(?,?,now()-interval '1 minute')", account, first, account, second);
            try (var blocker = java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
                blocker.setAutoCommit(false);
                try (var lock = blocker.prepareStatement("SELECT evidence_id FROM resume_evidence_outbox WHERE account_id=? AND evidence_id=? FOR UPDATE")) {
                    lock.setLong(1, account); lock.setLong(2, first); lock.executeQuery().close();
                }
                var pool = Executors.newSingleThreadExecutor();
                try {
                    pool.submit(() -> worker.process()).get(5, TimeUnit.SECONDS);
                    assertThat(jdbc.queryForObject("SELECT completed_at IS NOT NULL FROM resume_evidence_outbox WHERE account_id=? AND evidence_id=?", Boolean.class, account, second)).isTrue();
                } finally { pool.shutdownNow(); }
                blocker.commit();
            }
        } finally { jdbc.update("DELETE FROM accounts WHERE id=?", account); }
    }

    private long account() {
        return jdbc.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,'fixture','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid", "resume lock");
    }
    private long conversation(long account) {
        jdbc.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", account);
        return jdbc.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1) RETURNING id", Long.class, account);
    }
    private ResumeUpload upload() {
        return new ResumeUpload("resume.pdf", "application/pdf", "a".repeat(64), "text", new byte[] {1});
    }
}
