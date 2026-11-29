package com.fieldward.mentor;

import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
class MentorProvenance {
    private final JdbcTemplate jdbc;

    MentorProvenance(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    long currentEpoch(long conversation) {
        return jdbc.queryForObject("SELECT generation_epoch FROM mentor_main_conversations WHERE id=?", Long.class, conversation);
    }

    // Claim already holds the conversation's exclusive row lock.
    void bindClaim(MentorTurnMapper.StoredTurn turn) {
        int inserted = jdbc.update("""
                INSERT INTO mentor_generation_contexts(conversation_id,turn_id,attempt,generation_epoch)
                SELECT c.id, t.id, t.attempt, c.generation_epoch
                FROM mentor_main_conversations c JOIN mentor_turns t ON t.conversation_id=c.id
                WHERE c.id=? AND t.id=? AND t.attempt=? AND t.status='STREAMING'
                """, turn.conversationId(), turn.id(), turn.attempt());
        if (inserted != 1) throw stale();
    }

    long claimedEpoch(MentorTurnMapper.StoredTurn turn) {
        var epochs = jdbc.queryForList("""
                SELECT generation_epoch FROM mentor_generation_contexts
                WHERE conversation_id=? AND turn_id=? AND attempt=?
                """, Long.class, turn.conversationId(), turn.id(), turn.attempt());
        if (epochs.size() != 1) throw stale();
        return epochs.getFirst();
    }

    // Call inside the context transaction. The shared row lock prevents a future
    // epoch writer from crossing the read-and-record boundary.
    long begin(MentorTurnMapper.StoredTurn turn) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Provenance requires a transaction");
        var epochs = jdbc.queryForList("""
                SELECT c.generation_epoch FROM mentor_main_conversations c
                JOIN mentor_turns t ON t.conversation_id=c.id
                WHERE c.id=? AND t.id=? AND t.attempt=? AND t.status='STREAMING'
                FOR SHARE OF c
                """, Long.class, turn.conversationId(), turn.id(), turn.attempt());
        if (epochs.isEmpty()) throw stale();
        return epochs.getFirst();
    }

    void record(MentorTurnMapper.StoredTurn turn, long epoch, Set<Reference> sources) {
        // Keep the conversation lock until the inserts commit, even if a future
        // caller invokes record without first calling begin.
        if (begin(turn) != epoch) throw stale();
        int changed = jdbc.update("""
                UPDATE mentor_turns SET provenance_status='PARTIAL'
                WHERE conversation_id=? AND id=? AND attempt=? AND status='STREAMING'
                  AND EXISTS (SELECT 1 FROM mentor_main_conversations c
                              WHERE c.id=mentor_turns.conversation_id AND c.generation_epoch=?)
                """, turn.conversationId(), turn.id(), turn.attempt(), epoch);
        if (changed != 1) throw stale();
        int recorded = jdbc.update("""
                INSERT INTO mentor_generation_contexts(conversation_id,turn_id,attempt,generation_epoch)
                VALUES (?,?,?,?)
                ON CONFLICT (conversation_id,turn_id,attempt) DO UPDATE
                    SET generation_epoch=EXCLUDED.generation_epoch
                    WHERE mentor_generation_contexts.generation_epoch=EXCLUDED.generation_epoch
                """, turn.conversationId(), turn.id(), turn.attempt(), epoch);
        if (recorded != 1) throw stale();
        for (var source : sources) {
            jdbc.update("""
                    INSERT INTO mentor_generation_sources(conversation_id,turn_id,attempt,source_type,source_id)
                    VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING
                    """, turn.conversationId(), turn.id(), turn.attempt(), source.type().name(), source.id());
        }
    }

    private ResponseStatusException stale() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "对话已过期");
    }

    enum Type { TURN, NOTE, FILE, RESUME, ASSESSMENT, SKILL_SESSION, INTERVIEW, LEARNING }
    record Reference(Type type, String id) {
        Reference(Type type, long id) { this(type, Long.toString(id)); }
        Reference(Type type, java.util.UUID id) { this(type, id.toString()); }
    }
}
