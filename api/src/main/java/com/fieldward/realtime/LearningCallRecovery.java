package com.fieldward.realtime;

import com.fieldward.credits.CreditService;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Reconciles prior local-learning reservations even when the local routes are disabled after restart. */
@Service
class LearningCallRecovery {
    private final JdbcTemplate db;
    private final RealtimeSessionService sessions;
    private final RealtimeAuthorization auth;
    private final CreditService credits;

    LearningCallRecovery(JdbcTemplate db, RealtimeSessionService sessions, RealtimeAuthorization auth, CreditService credits) {
        this.db=db;
        this.sessions=sessions;
        this.auth=auth;
        this.credits=credits;
    }

    void endWithoutNote(long owner,UUID id) {
        // A dispatched ordinary text lesson has its own metered result. Cancellation must not release its in-flight reservation.
        int paidOrInFlight=db.update("""
            UPDATE realtime_sessions s SET status='PAUSED',summary='',updated_at=now()
            WHERE s.id=? AND s.account_id=? AND s.purpose='LEARNING' AND s.status='ACTIVE'
            AND EXISTS(SELECT 1 FROM realtime_provider_gate g WHERE g.session_id=s.id AND g.segment=0 AND g.state='STARTED')
            """,id,owner);
        if (paidOrInFlight==0 && !sessions.get(owner,id).status().equals("PAUSED")) {
            sessions.abortBeforeProvider(owner,id);
            db.update("UPDATE realtime_sessions SET summary='' WHERE id=?",id);
        }
    }
    @Scheduled(fixedDelayString="${fieldward.realtime.learning-cleanup-interval-ms:60000}",
               initialDelayString="${fieldward.realtime.learning-cleanup-initial-delay-ms:60000}")
    @Transactional
    public void recoverExpiredLearning() {
        var expired=db.query("""
            SELECT s.account_id,s.id,s.revision,COALESCE(r.status='ACTIVE',false) AS held,
                   EXISTS(SELECT 1 FROM ai_provider_calls p WHERE p.account_id=s.account_id
                          AND p.reservation_id=r.request_id AND p.operation='learning_call'
                          AND p.request_id=s.id::text AND p.usage_status='KNOWN' AND p.total_tokens>0
                          AND EXISTS(SELECT 1 FROM realtime_provider_gate g WHERE g.session_id=s.id AND g.segment=0 AND g.state='STARTED')) AS known_usage
            FROM realtime_sessions s
            LEFT JOIN credit_reservations r ON r.request_id='realtime:' || s.id || ':0' AND r.account_id=s.account_id
            WHERE s.purpose='LEARNING' AND s.local_synthetic AND s.updated_at < now()-interval '6 minutes'
              AND (s.status='ACTIVE' OR (s.status='PAUSED' AND r.status='ACTIVE'))
              AND NOT EXISTS(SELECT 1 FROM realtime_consumed_grants g WHERE g.session_id=s.id AND g.expires_at>=?)
            ORDER BY s.account_id,s.updated_at LIMIT 50 FOR UPDATE OF s SKIP LOCKED
            """,(r,n)->new Expired(r.getLong(1),r.getObject(2,UUID.class),r.getInt(3),r.getBoolean(4),r.getBoolean(5)),
            auth.nowEpoch());
        for (var call:expired) {
            if (call.held()) {
                String reservation="realtime:"+call.id()+":0";
                // An accepted answer proves the generated exercise reached the student. Unknown or undelivered
                // calls follow the text-learning failure policy. Provider usage remains available for accounting.
                if (call.revision()>0 && call.knownUsage()) credits.settleAi(reservation);
                else credits.releaseIfPresent(reservation);
            }
            endWithoutNote(call.owner(),call.id());
        }
    }
    private record Expired(long owner,UUID id,int revision,boolean held,boolean knownUsage) {}
}
