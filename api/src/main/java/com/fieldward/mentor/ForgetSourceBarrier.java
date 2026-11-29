package com.fieldward.mentor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Coordinates account-scoped source writers with a future forget snapshot. */
@Component
public class ForgetSourceBarrier {
    private final JdbcTemplate jdbc;
    public ForgetSourceBarrier(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    // Must precede account, conversation, credit and source row locks. The namespace
    // is separate from other advisory locks and the transaction owns the lock to commit.
    public void lock(long account) {
        requireTransaction();
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended('fieldward-forget-source:' || CAST(? AS text), 0)) IS NULL", Boolean.class, account);
    }

    public boolean tryLock(long account) {
        requireTransaction();
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(hashtextextended('fieldward-forget-source:' || CAST(? AS text), 0))", Boolean.class, account));
    }

    private void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Source barrier requires a transaction");
    }
}
