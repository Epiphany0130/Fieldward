package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;

class MentorProvenanceTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired MentorTurnMapper turns;
    @Autowired MentorProvenance provenance;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;

    @Test
    void concurrentRetryInvalidatesOldContextAndEpochUpdateWaitsForReader() throws Exception {
        long account = jdbc.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,'fixture','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid", "provenance concurrency");
        jdbc.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", account);
        long conversation = jdbc.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1) RETURNING id", Long.class, account);
        var turn = turns.start(conversation, null, UUID.randomUUID().toString(), "hello", 75);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var retryDone = new java.util.concurrent.CountDownLatch(1);
        try {
            var reader = executor.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(status -> {
                long epoch = provenance.begin(turn);
                entered.countDown();
                try {
                    if (!retryDone.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("retry timed out");
                } catch (InterruptedException e) { throw new RuntimeException(e); }
                assertThatThrownBy(() -> provenance.record(turn, epoch, Set.of())).isInstanceOf(ResponseStatusException.class);
                return null;
            }));
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            jdbc.update("UPDATE mentor_turns SET status='INTERRUPTED',lease_until=NULL WHERE id=?", turn.id());
            var retry = turns.retry(turn.id(), 75);
            var writerStarted = new java.util.concurrent.CountDownLatch(1);
            var writer = executor.submit(() -> {
                writerStarted.countDown();
                return jdbc.update("UPDATE mentor_main_conversations SET generation_epoch=generation_epoch+1 WHERE id=?", conversation);
            });
            assertThat(writerStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> writer.get(250, java.util.concurrent.TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);
            retryDone.countDown();
            reader.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(writer.get(5, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT provenance_status FROM mentor_turns WHERE id=?", String.class, retry.id())).isEqualTo("UNKNOWN");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_generation_contexts WHERE turn_id=?", Integer.class, turn.id())).isZero();
        } finally {
            retryDone.countDown();
            executor.shutdownNow();
            jdbc.update("DELETE FROM accounts WHERE id=?", account);
        }
    }

    @Test @Transactional
    void staleEpochAndAttemptCannotRecordContext() {
        long account = jdbc.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,'fixture','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid", "provenance");
        jdbc.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", account);
        long conversation = jdbc.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1) RETURNING id", Long.class, account);
        var turn = turns.start(conversation, null, UUID.randomUUID().toString(), "hello", 75);
        long epoch = provenance.begin(turn);
        jdbc.update("UPDATE mentor_main_conversations SET generation_epoch=generation_epoch+1 WHERE id=?", conversation);
        assertThatThrownBy(() -> provenance.record(turn, epoch, Set.of(new MentorProvenance.Reference(MentorProvenance.Type.RESUME, 1))))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_generation_contexts WHERE turn_id=?", Integer.class, turn.id())).isZero();
        long nextEpoch = provenance.begin(turn);
        jdbc.update("UPDATE mentor_turns SET status='INTERRUPTED',lease_until=NULL WHERE id=?", turn.id());
        var retry = turns.retry(turn.id(), 75);
        assertThatThrownBy(() -> provenance.record(turn, nextEpoch, Set.of())).isInstanceOf(ResponseStatusException.class);
        assertThat(jdbc.queryForObject("SELECT provenance_status FROM mentor_turns WHERE id=?", String.class, turn.id())).isEqualTo("UNKNOWN");
        provenance.record(retry, provenance.begin(retry), Set.of());
        assertThat(jdbc.queryForObject("SELECT generation_epoch FROM mentor_generation_contexts WHERE turn_id=? AND attempt=?", Long.class, retry.id(), retry.attempt())).isEqualTo(nextEpoch);
    }
}
