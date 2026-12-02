package com.fieldward.realtime;

import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Short-lived creation intents; must be consumed in the same transaction as session creation. */
@Service
class DiagnosisIntent {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LocalDiagnosisExperiment localDiagnosis;
    private final JdbcTemplate db;
    private final com.fieldward.mentor.DiagnosisSessions diagnosis;
    private final RealtimeSessionService sessions;
    DiagnosisIntent(JdbcTemplate db, com.fieldward.mentor.DiagnosisSessions diagnosis, RealtimeSessionService sessions) { this.db=db; this.diagnosis=diagnosis; this.sessions=sessions; }
    @Transactional
    UUID issue(long account) {
        if (db.query("SELECT id FROM accounts WHERE id=? FOR UPDATE",(r,n)->r.getLong(1),account).isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (localDiagnosis != null) reclaimExpiredLocalReservations(account);
        String reclaimable="expires_at<=clock_timestamp() AND (state<>'CONSUMED' OR session_id IS NULL OR EXISTS(SELECT 1 FROM realtime_sessions s WHERE s.id=diagnosis_creation_intents.session_id AND s.status='COMPLETED'))";
        db.update("DELETE FROM diagnosis_creation_intents WHERE id IN (SELECT id FROM diagnosis_creation_intents WHERE account_id=? AND "+reclaimable+" FOR UPDATE SKIP LOCKED)", account);
        db.update("DELETE FROM diagnosis_creation_intents WHERE id IN (SELECT id FROM diagnosis_creation_intents WHERE "+reclaimable+" ORDER BY expires_at,id LIMIT 100 FOR UPDATE SKIP LOCKED)");
        if (db.queryForObject("SELECT count(*) FROM diagnosis_creation_intents WHERE account_id=?",Integer.class,account)>=100) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        UUID id=UUID.randomUUID();
        db.update("INSERT INTO diagnosis_creation_intents(id,account_id,expires_at,state,local_synthetic) VALUES (?,?,clock_timestamp()+interval '5 minutes','ISSUED',?)",id,account,localDiagnosis != null);
        return id;
    }
    /** Caller holds the account lock. Live registered operations belong to the Python outbox. */
    private void reclaimExpiredLocalReservations(long account) {
        var abandoned = db.queryForList("""
                SELECT s.id FROM diagnosis_creation_intents i
                JOIN realtime_sessions s ON s.id=i.session_id AND s.account_id=i.account_id
                JOIN realtime_provider_gate g ON g.session_id=s.id AND g.segment=s.segment
                WHERE i.account_id=? AND i.local_synthetic AND i.state='CONSUMED'
                    AND i.expires_at<=clock_timestamp() AND s.status='ACTIVE'
                    AND s.local_synthetic AND s.purpose='DIAGNOSIS' AND s.mode='PHONE' AND g.state='NOT_STARTED'
                FOR UPDATE OF s SKIP LOCKED
                """, UUID.class, account);
        for (UUID session : abandoned) {
            // Re-read under the session lock in case registration just committed.
            boolean registered = Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM diagnosis_operations o JOIN realtime_sessions s ON s.id=o.session_id
                        WHERE s.id=? AND o.epoch=s.diagnosis_epoch AND NOT o.cancelled)
                    """, Boolean.class, session));
            if (!registered) sessions.abortBeforeProvider(account, session);
        }
        db.update("""
                UPDATE diagnosis_creation_intents i SET state='CANCELLED'
                FROM realtime_sessions s JOIN realtime_provider_gate g
                    ON g.session_id=s.id AND g.segment=s.segment-1
                JOIN credit_reservations r ON r.request_id='realtime:' || s.id || ':' || g.segment
                WHERE i.account_id=? AND i.local_synthetic AND i.state='CONSUMED' AND i.session_id=s.id
                    AND s.account_id=i.account_id AND s.local_synthetic AND s.purpose='DIAGNOSIS' AND s.mode='PHONE'
                    AND s.status='PAUSED' AND g.state='ABORTED' AND r.status='RELEASED'
                """, account);
    }

    @Transactional
    void cancel(long account, UUID id) {
        lockOrder(account,id);
        var row=lock(account,id);
        if ("CANCELLED".equals(row.state())) return;
        if ("CONSUMED".equals(row.state())) {
            if (row.session()==null) throw new ResponseStatusException(HttpStatus.CONFLICT,"会话不可用");
            sessions.abortBeforeProvider(account,row.session());
        } else if (!"ISSUED".equals(row.state())) throw new ResponseStatusException(HttpStatus.CONFLICT);
        db.update("UPDATE diagnosis_creation_intents SET state='CANCELLED' WHERE id=?",id);
    }
    record Row(String state, UUID session, String direction, String mode, boolean localSynthetic) {}
    private Row lock(long account, UUID id) {
        var row = db.query("""
                SELECT state,session_id,direction_id,mode,local_synthetic FROM diagnosis_creation_intents
                WHERE id=? AND account_id=? FOR UPDATE
                """, (r,n) -> new Row(r.getString(1),r.getObject(2,UUID.class),r.getString(3),r.getString(4),r.getBoolean(5)),id,account)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (localDiagnosis != null) {
            if (!row.localSynthetic()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            if (row.session() != null) localDiagnosis.requirePhone(account, row.session());
        }
        return row;
    }
    private void lockOrder(long account, UUID id) {
        if (id==null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        sessions.lockStartRequest(id.toString());
        if (db.query("SELECT id FROM accounts WHERE id=? FOR UPDATE",(r,n)->r.getLong(1),account).isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private LocalDiagnosisProgress localProgress;

    @Transactional
    RealtimeSessionService.SessionView start(long account, UUID id, String direction, String mode) {
        return startOrResume(account,id,direction,mode,null);
    }

    @Transactional
    RealtimeSessionService.SessionView resume(long account, UUID intent, String direction, UUID session) {
        if (localProgress == null || session == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return startOrResume(account,intent,direction,"PHONE",session);
    }

    private RealtimeSessionService.SessionView startOrResume(long account, UUID id, String direction, String mode, UUID resumeSession) {
        lockOrder(account,id);
        var row=lock(account,id);
        if ("CONSUMED".equals(row.state())) {
            if (row.session()==null || (resumeSession!=null && !resumeSession.equals(row.session())) || !java.util.Objects.equals(direction,row.direction()) || !java.util.Objects.equals(mode,row.mode())) throw new ResponseStatusException(HttpStatus.CONFLICT);
            return sessions.get(account,row.session());
        }
        if (!"ISSUED".equals(row.state()) || !Boolean.TRUE.equals(db.queryForObject("SELECT expires_at>clock_timestamp() FROM diagnosis_creation_intents WHERE id=?",Boolean.class,id))) throw new ResponseStatusException(HttpStatus.CONFLICT);
        if (localDiagnosis != null) reclaimExpiredLocalReservations(account);
        // lockOrder holds the account row across this check and the new reservation.
        if (localDiagnosis != null && Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM realtime_sessions s JOIN credit_reservations r
                    ON r.request_id = 'realtime:' || s.id || ':' || s.segment
                    WHERE s.account_id=? AND s.purpose='DIAGNOSIS' AND r.status='ACTIVE')
                """, Boolean.class, account))) {
            var held = new ResponseStatusException(HttpStatus.CONFLICT, "上一次诊断仍有积分预留，请先核实积分记录。");
            held.getBody().setProperty("code", "DIAGNOSIS_RESERVATION_HELD");
            throw held;
        }
        // The start request lock also prevents a historical request from being re-labelled as local.
        if (localDiagnosis != null && Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM realtime_sessions WHERE start_request=?)", Boolean.class, id.toString())))
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        RealtimeSessionService.SessionView session;
        if (resumeSession == null) {
            session = diagnosis.start(account,direction,mode,id.toString());
        } else {
            var previous = localProgress.latest(account,direction);
            if (previous == null || !resumeSession.equals(previous.sessionId())) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            if (!"PAUSED".equals(previous.status())) throw new ResponseStatusException(HttpStatus.CONFLICT);
            // A late cancellation for an older connection must never release the new segment.
            db.update("UPDATE diagnosis_creation_intents SET state='CANCELLED' WHERE session_id=? AND account_id=? AND state='CONSUMED'",resumeSession,account);
            session = sessions.resume(account,resumeSession);
        }
        if (localDiagnosis != null)
            db.update("UPDATE realtime_sessions SET local_synthetic=true WHERE id=? AND account_id=?",session.id(),account);
        db.update("UPDATE diagnosis_creation_intents SET state='CONSUMED',session_id=?,direction_id=?,mode=? WHERE id=?",session.id(),direction,mode,id);
        return session;
    }
}
