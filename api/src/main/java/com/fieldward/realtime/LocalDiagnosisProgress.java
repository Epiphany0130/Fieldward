package com.fieldward.realtime;

import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** A completed local exercise records its category only. Synthetic media cannot establish skill evidence. */
@Service
@Profile("local-diagnosis")
class LocalDiagnosisProgress {
    record Progress(UUID sessionId, String status, int revision, String summary, String question, String mode) {}
    private final JdbcTemplate db;
    private final RealtimeSessionService sessions;

    LocalDiagnosisProgress(JdbcTemplate db, RealtimeSessionService sessions) {
        this.db = db;
        this.sessions = sessions;
    }

    @Transactional(readOnly=true)
    public Progress latest(long owner, String direction, String mode) {
        var data = db.query("""
                SELECT id,status,revision,summary,state,local_diagnosis_question,mode FROM (
                SELECT DISTINCT ON (s.mode) s.id,s.status,s.revision,s.summary,g.state,s.local_diagnosis_question,s.mode,s.created_at
                FROM realtime_sessions s
                JOIN diagnosis_session_context c ON c.session_id=s.id
                JOIN career_targets t ON t.account_id=s.account_id
                JOIN career_assessments a ON a.id=t.assessment_id AND a.account_id=t.account_id AND a.direction_id=c.direction_id
                LEFT JOIN realtime_provider_gate g ON g.session_id=s.id AND g.segment=s.segment
                WHERE s.account_id=? AND s.purpose='DIAGNOSIS' AND s.local_synthetic AND s.mode IN ('PHONE','VIDEO') AND (?::text IS NULL OR s.mode=?)
                  AND c.direction_id=? AND EXISTS(SELECT 1 FROM diagnosis_operations o WHERE o.session_id=s.id AND o.epoch IS NOT NULL)
                ORDER BY s.mode,s.created_at DESC,s.id DESC
                ) latest WHERE status<>'COMPLETED' ORDER BY created_at DESC,id DESC LIMIT 1
                """, (r,n)->new Progress(r.getObject(1,UUID.class),!"COMPLETED".equals(r.getString(2)) && "STARTED".equals(r.getString(5))?"REVIEW":r.getString(2),
                        r.getInt(3),r.getString(4),r.getString(6)==null ? question(r.getInt(3)) : r.getString(6),r.getString(7)),owner,mode,mode,direction);
        return data.isEmpty() ? null : data.getFirst();
    }

    @Transactional
    public Progress restore(long owner, UUID session, UUID operation, long epoch) {
        sessions.authorizeDiagnosisRecovery(owner,session,operation,epoch);
        var current = sessions.get(owner,session);
        if (!"ACTIVE".equals(current.status())) throw new ResponseStatusException(HttpStatus.CONFLICT);
        String prompt = db.queryForObject("SELECT local_diagnosis_question FROM realtime_sessions WHERE id=?",String.class,session);
        if (prompt == null) {
            prompt = question(current.revision());
            db.update("UPDATE realtime_sessions SET local_diagnosis_question=? WHERE id=?",prompt,session);
        }
        return new Progress(session,current.status(),current.revision(),current.summary(),prompt,current.mode());
    }

    @Transactional
    public Progress answer(long owner, UUID session, UUID operation, long epoch, int revision) {
        var previous = restore(owner,session,operation,epoch);
        if (revision == previous.revision()) return previous;
        String summary = revision == 1 ? "完成了练习项目介绍，能力待验证。" :
                revision == 2 ? "完成了练习项目介绍与个人职责说明，能力待验证。" : "完成了项目介绍、职责说明和验证方法练习，能力待验证。";
        var saved = sessions.checkpoint(owner,session,revision,summary);
        String prompt = question(saved.revision());
        db.update("UPDATE realtime_sessions SET local_diagnosis_question=? WHERE id=?",prompt,session);
        return new Progress(session,saved.status(),saved.revision(),saved.summary(),prompt,saved.mode());
    }

    static String question(int revision) {
        return switch (revision) {
            case 0 -> "请简短介绍一个练习项目。";
            case 1 -> "请说明你在项目中负责的部分。";
            default -> "你是怎样验证项目结果的？";
        };
    }
}
