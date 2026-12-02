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
    DiagnosisIntent(JdbcTemplate db) { this.db=db; }
    @Transactional
    UUID issue(long account) {
        if (db.query("SELECT id FROM accounts WHERE id=? FOR UPDATE",(r,n)->r.getLong(1),account).isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        db.update("DELETE FROM diagnosis_creation_intents WHERE account_id=? AND expires_at<=clock_timestamp()", account);
        db.update("DELETE FROM diagnosis_creation_intents WHERE id IN (SELECT id FROM diagnosis_creation_intents WHERE expires_at<=clock_timestamp() ORDER BY expires_at,id LIMIT 100 FOR UPDATE SKIP LOCKED)");
        if (db.queryForObject("SELECT count(*) FROM diagnosis_creation_intents WHERE account_id=?",Integer.class,account)>=100) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        UUID id=UUID.randomUUID();
        db.update("INSERT INTO diagnosis_creation_intents(id,account_id,expires_at,state) VALUES (?,?,clock_timestamp()+interval '5 minutes','ISSUED')",id,account);
        return id;
    }
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    void consume(long account, UUID id) { change(account,id,"CONSUMED"); }
    @Transactional
    void cancel(long account, UUID id) { change(account,id,"CANCELLED"); }
    private void change(long account, UUID id, String state) {
        if (id==null || db.update("UPDATE diagnosis_creation_intents SET state=? WHERE id=? AND account_id=? AND state='ISSUED' AND expires_at>clock_timestamp()",state,id,account)!=1) throw new ResponseStatusException(HttpStatus.CONFLICT,"创建意图已失效");
    }
}
