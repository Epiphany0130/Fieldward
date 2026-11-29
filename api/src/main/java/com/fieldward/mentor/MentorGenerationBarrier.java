package com.fieldward.mentor;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.core.ConnectionCallback;

/** Database coordination primitive, not yet a complete forget or stream implementation. */
@Component
class MentorGenerationBarrier {
    private final JdbcTemplate jdbc;
    private final ForgetSourceBarrier sources;
    private final TransactionTemplate transaction;

    MentorGenerationBarrier(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.sources = new ForgetSourceBarrier(jdbc);
        this.transaction = new TransactionTemplate(manager);
    }

    // Acquire before reading the confirmation snapshot, and hold through invalidation
    // and deletion. READ COMMITTED is essential: a repeatable-read snapshot taken
    // while waiting for this lock can predate a writer that just committed.
    // Callers must acquire this lock before proposal, turn, or source row locks.
    void lockForSnapshot(long conversation) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Snapshot barrier requires a transaction");
        Integer isolation = jdbc.execute((ConnectionCallback<Integer>) connection -> connection.getTransactionIsolation());
        if (isolation == null || isolation != java.sql.Connection.TRANSACTION_READ_COMMITTED)
            throw new IllegalStateException("Snapshot barrier requires READ COMMITTED isolation");
        var owners = jdbc.queryForList("SELECT account_id FROM mentor_main_conversations WHERE id=?", Long.class, conversation);
        if (owners.size() != 1) throw new IllegalArgumentException("Conversation not found");
        sources.lock(owners.getFirst());
        var rows = jdbc.queryForList("SELECT id FROM mentor_main_conversations WHERE id=? FOR UPDATE", Long.class, conversation);
        if (rows.size() != 1) throw new IllegalArgumentException("Conversation not found");
    }

    // Writers must take this before locking any source or turn rows and retain it
    // until commit. The exclusive snapshot barrier then excludes these writes.
    void lockWriter(long conversation) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Writer barrier requires a transaction");
        var rows = jdbc.queryForList("SELECT id FROM mentor_main_conversations WHERE id=? FOR SHARE", Long.class, conversation);
        if (rows.size() != 1) throw new IllegalArgumentException("Conversation not found");
    }

    // The caller must include invalidation and its associated mutations in one transaction.
    long invalidate(long conversation) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Invalidation requires a transaction");
        List<Long> epochs = jdbc.queryForList("""
                UPDATE mentor_main_conversations SET generation_epoch=generation_epoch+1
                WHERE id=? RETURNING generation_epoch
                """, Long.class, conversation);
        if (epochs.size() != 1) throw new IllegalArgumentException("Conversation not found");
        return epochs.getFirst();
    }

    // The callback runs while a shared database row lock is held. This coordinates
    // across application instances, but cannot retract bytes already sent or buffered.
    boolean withCurrentEpoch(long conversation, long epoch, CheckedAction action) throws Exception {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Output must use its own transaction");
        try {
            return Boolean.TRUE.equals(transaction.execute(status -> {
                List<Long> current = jdbc.queryForList("""
                        SELECT generation_epoch FROM mentor_main_conversations WHERE id=? FOR SHARE
                        """, Long.class, conversation);
                if (current.isEmpty() || current.getFirst() != epoch) return false;
                try { action.run(); } catch (Exception error) { throw new ActionFailed(error); }
                return true;
            }));
        } catch (ActionFailed error) {
            throw error.cause;
        }
    }

    // Lock the conversation before the turn, matching claim/retry's lock order.
    // Holding the turn lock also serializes output against interruption and retry.
    boolean withCurrentAttempt(long conversation, long turn, int attempt, long epoch, MentorTurnMapper.Status expectedStatus, CheckedAction action) throws Exception {
        try { return withCurrentEpoch(conversation, epoch, () -> {
            var matches = jdbc.queryForList("""
                    SELECT id FROM mentor_turns
                    WHERE conversation_id=? AND id=? AND attempt=? AND status=?
                    FOR UPDATE
                    """, Long.class, conversation, turn, attempt, expectedStatus.name());
            if (matches.isEmpty()) throw new StaleAttempt();
            action.run();
        }); } catch (StaleAttempt stale) { return false; }
    }

    private static class StaleAttempt extends Exception {}

    @FunctionalInterface interface CheckedAction { void run() throws Exception; }
    private static class ActionFailed extends RuntimeException {
        final Exception cause;
        ActionFailed(Exception cause) { super(cause); this.cause = cause; }
    }
}
