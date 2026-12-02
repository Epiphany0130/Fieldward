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
    private final JdbcTemplate db;
    private final com.fieldward.mentor.DiagnosisSessions diagnosis;
    private final RealtimeSessionService sessions;
    DiagnosisIntent(JdbcTemplate db, com.fieldward.mentor.DiagnosisSessions diagnosis, RealtimeSessionService sessions) { this.db=db; this.diagnosis=diagnosis; this.sessions=sessions; }
    @Transactional
    UUID issue(long account) {
        if (db.query("SELECT id FROM accounts WHERE id=? FOR UPDATE",(r,n)->r.getLong(1),account).isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        String reclaimable="expires_at<=clock_timestamp() AND (state<>'CONSUMED' OR session_id IS NULL OR EXISTS(SELECT 1 FROM realtime_sessions s WHERE s.id=diagnosis_creation_intents.session_id AND s.status='COMPLETED'))";
        db.update("DELETE FROM diagnosis_creation_intents WHERE id IN (SELECT id FROM diagnosis_creation_intents WHERE account_id=? AND "+reclaimable+" FOR UPDATE SKIP LOCKED)", account);
        db.update("DELETE FROM diagnosis_creation_intents WHERE id IN (SELECT id FROM diagnosis_creation_intents WHERE "+reclaimable+" ORDER BY expires_at,id LIMIT 100 FOR UPDATE SKIP LOCKED)");
        if (db.queryForObject("SELECT count(*) FROM diagnosis_creation_intents WHERE account_id=?",Integer.class,account)>=100) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        UUID id=UUID.randomUUID();
        db.update("INSERT INTO diagnosis_creation_intents(id,account_id,expires_at,state) VALUES (?,?,clock_timestamp()+interval '5 minutes','ISSUED')",id,account);
        return id;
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
    record Row(String state, UUID session, String direction, String mode) {}
    private Row lock(long account, UUID id) {
        return db.query("SELECT state,session_id,direction_id,mode FROM diagnosis_creation_intents WHERE id=? AND account_id=? FOR UPDATE",(r,n)->new Row(r.getString(1),r.getObject(2,UUID.class),r.getString(3),r.getString(4)),id,account).stream().findFirst().orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND));
    }
    private void lockOrder(long account, UUID id) {
        if (id==null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        sessions.lockStartRequest(id.toString());
        if (db.query("SELECT id FROM accounts WHERE id=? FOR UPDATE",(r,n)->r.getLong(1),account).isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
    @Transactional
    RealtimeSessionService.SessionView start(long account, UUID id, String direction, String mode) {
        lockOrder(account,id);
        var row=lock(account,id);
        if ("CONSUMED".equals(row.state())) {
            if (row.session()==null || !java.util.Objects.equals(direction,row.direction()) || !java.util.Objects.equals(mode,row.mode())) throw new ResponseStatusException(HttpStatus.CONFLICT);
            return sessions.get(account,row.session());
        }
        if (!"ISSUED".equals(row.state()) || !Boolean.TRUE.equals(db.queryForObject("SELECT expires_at>clock_timestamp() FROM diagnosis_creation_intents WHERE id=?",Boolean.class,id))) throw new ResponseStatusException(HttpStatus.CONFLICT);
        var session=diagnosis.start(account,direction,mode,id.toString());
        db.update("UPDATE diagnosis_creation_intents SET state='CONSUMED',session_id=?,direction_id=?,mode=? WHERE id=?",session.id(),direction,mode,id);
        return session;
    }
}
