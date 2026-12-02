package com.fieldward.realtime;

import com.fieldward.credits.CreditService;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class RealtimeSessionService {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LocalDiagnosisExperiment localDiagnosis;
    private final JdbcTemplate db;
    private final CreditService credits;
    public RealtimeSessionService(JdbcTemplate db, CreditService credits) { this.db = db; this.credits = credits; }
    public record SessionView(UUID id, String purpose, String mode, String status, int revision, String summary) {}
    private ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
    private void valid(String value) { if (value == null || value.isBlank() || value.length() > 150) throw new IllegalArgumentException("invalid request"); }
    private SessionView read(long accountId, UUID id, boolean lock) {
        return db.query("SELECT id, purpose, mode, status, revision, summary FROM realtime_sessions WHERE id = ? AND account_id = ?" + (lock ? " FOR UPDATE" : ""),
            (rs, n) -> new SessionView(rs.getObject("id", UUID.class), rs.getString("purpose"), rs.getString("mode"), rs.getString("status"), rs.getInt("revision"), rs.getString("summary")), id, accountId)
            .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在"));
    }
    @Transactional(readOnly = true)
    public SessionView get(long accountId, UUID id) { return read(accountId, id, false); }
    @Transactional(readOnly = true)
    public SessionView findDiagnosisStart(long accountId, String requestId) {
        valid(requestId);
        return db.query("SELECT id, purpose, mode, status, revision, summary FROM realtime_sessions WHERE account_id=? AND start_request=? AND purpose='DIAGNOSIS'",
            (rs, n) -> new SessionView(rs.getObject("id", UUID.class), rs.getString("purpose"), rs.getString("mode"), rs.getString("status"), rs.getInt("revision"), rs.getString("summary")), accountId, requestId)
            .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在"));
    }
    /** Acquire before account locks when composing session creation with other operations. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void lockStartRequest(String requestId) {
        valid(requestId);
        db.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", Object.class, "realtime-start:" + requestId);
    }
    @Transactional
    public SessionView start(long accountId, String purpose, String mode, String requestId) {
        if (!Set.of("DIAGNOSIS", "INTERVIEW", "SKILLS").contains(purpose)) throw new IllegalArgumentException("invalid session purpose");
        return start(accountId, purpose, mode, requestId, purpose);
    }
    @Transactional
    public SessionView startLearning(long accountId, String mode, String requestId, boolean generateLesson) {
        return start(accountId, "LEARNING", mode, requestId, generateLesson ? "LEARNING" : null);
    }
    private SessionView start(long accountId, String purpose, String mode, String requestId, String creditStage) {
        valid(requestId);
        if (!Set.of("PHONE", "VIDEO").contains(mode)) throw new IllegalArgumentException("invalid session");
        lockStartRequest(requestId);
        var existing = db.queryForList("SELECT id, account_id, purpose, mode FROM realtime_sessions WHERE start_request = ?", requestId);
        if (!existing.isEmpty()) {
            var row = existing.get(0);
            if (((Number) row.get("account_id")).longValue() != accountId || !purpose.equals(row.get("purpose")) || !mode.equals(row.get("mode"))) throw conflict("请求标识已使用");
            return read(accountId, (UUID) row.get("id"), false);
        }
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id, account_id, start_request, purpose, mode, status) VALUES (?, ?, ?, ?, ?, 'ACTIVE')", id, accountId, requestId, purpose, mode);
        if (creditStage != null) credits.reserveAi(accountId, "realtime:" + id + ":0", creditStage);
        db.update("INSERT INTO realtime_provider_gate(session_id,segment,state) VALUES (?,0,'NOT_STARTED')", id);
        return read(accountId, id, false);
    }
    @Transactional
    public SessionView checkpoint(long accountId, UUID id, int revision, String summary) {
        if (summary == null || summary.length() > 600) throw new IllegalArgumentException("invalid summary");
        var current = read(accountId, id, true);
        if (!current.status().equals("ACTIVE")) throw conflict("会话未进行");
        if (revision == current.revision() && summary.equals(current.summary())) return current;
        if (revision != current.revision() + 1) throw conflict("修订号不匹配");
        db.update("UPDATE realtime_sessions SET revision = ?, summary = ?, updated_at = now() WHERE id = ?", revision, summary, id);
        return read(accountId, id, false);
    }
    /** Records transport liveness without persisting media or transcripts. */
    @Transactional
    public SessionView heartbeat(long accountId, UUID id) {
        var current = read(accountId, id, true);
        if (!current.status().equals("ACTIVE")) throw conflict("会话未进行");
        if (db.update("UPDATE realtime_sessions SET updated_at = now() WHERE id = ? AND updated_at >= now() - interval '30 minutes'", id) != 1)
            throw conflict("会话已超时");
        return current;
    }
    @Transactional
    public SessionView segment(long accountId, UUID id, String eventId, int segment) {
        valid(eventId);
        db.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", Object.class, "realtime-event:" + eventId);
        var current = read(accountId, id, true);
        var existing = db.queryForList("SELECT session_id, segment FROM realtime_events WHERE event_id = ?", eventId);
        if (!existing.isEmpty()) {
            var row = existing.get(0);
            if (!id.equals(row.get("session_id")) || segment != ((Number) row.get("segment")).intValue()) throw conflict("事件标识已使用");
            return current;
        }
        int expected = db.queryForObject("SELECT segment FROM realtime_sessions WHERE id = ?", Integer.class, id);
        if (!current.status().equals("ACTIVE") || segment != expected) throw conflict("事件顺序不匹配");
        credits.settleAi("realtime:" + id + ":" + segment);
        db.update("INSERT INTO realtime_events(event_id, session_id, segment) VALUES (?, ?, ?)", eventId, id, segment);
        db.update("UPDATE realtime_sessions SET status = 'PAUSED', segment = segment + 1, updated_at = now() WHERE id = ?", id);
        return read(accountId, id, false);
    }
    @Transactional
    public SessionView resume(long accountId, UUID id) {
        var current = read(accountId, id, true);
        if (!current.status().equals("PAUSED")) throw conflict("会话无法恢复");
        int segment = db.queryForObject("SELECT segment FROM realtime_sessions WHERE id = ?", Integer.class, id);
        var gate = db.query("SELECT state FROM realtime_provider_gate WHERE session_id=? AND segment=?", (r,n)->r.getString(1), id, segment);
        if (!gate.isEmpty()) throw conflict("会话费用待核实，暂无法恢复");
        credits.reserveAi(accountId, "realtime:" + id + ":" + segment, current.purpose());
        db.update("INSERT INTO realtime_provider_gate(session_id,segment,state) VALUES (?,?,'NOT_STARTED')", id, segment);
        db.update("UPDATE realtime_sessions SET status = 'ACTIVE', updated_at = now() WHERE id = ?", id);
        return read(accountId, id, false);
    }
    @Transactional
    public void expire() {
        var expired = db.queryForList("SELECT id, segment FROM realtime_sessions WHERE status = 'ACTIVE' AND updated_at < now() - interval '30 minutes' FOR UPDATE SKIP LOCKED");
        for (var row : expired) {
            UUID id = (UUID) row.get("id");
            int segment = ((Number) row.get("segment")).intValue();
            int aborted = db.update("UPDATE realtime_provider_gate SET state='ABORTED' WHERE session_id=? AND segment=? AND state='NOT_STARTED'", id, segment);
            if (aborted == 1) credits.releaseIfPresent("realtime:" + id + ":" + segment);
            else db.update("INSERT INTO realtime_provider_gate(session_id,segment,state) VALUES (?,?,'STARTED') ON CONFLICT DO NOTHING", id, segment);
            db.update("""
                    UPDATE realtime_sessions SET status='PAUSED', segment=segment+?,
                        diagnosis_epoch=diagnosis_epoch+CASE WHEN local_synthetic AND purpose='DIAGNOSIS' THEN ? ELSE 0 END,
                        updated_at=now() WHERE id=?
                    """,aborted,aborted,id);
        }
    }

    /** The only permitted provider dispatch path must call this before any external request. */
    @Transactional
    public void markProviderStarted(long accountId, UUID id) {
        var session = read(accountId, id, true);
        if (!session.status().equals("ACTIVE")) throw conflict("会话未进行");
        int segment = db.queryForObject("SELECT segment FROM realtime_sessions WHERE id=?", Integer.class, id);
        int updated = db.update("UPDATE realtime_provider_gate SET state='STARTED' WHERE session_id=? AND segment=? AND state IN ('NOT_STARTED','STARTED')", id, segment);
        if (updated != 1) throw conflict("会话费用状态未知");
    }

    @Transactional
    public SessionView abortBeforeProvider(long accountId, UUID id) {
        var session = read(accountId, id, true);
        int segment = db.queryForObject("SELECT segment FROM realtime_sessions WHERE id=?", Integer.class, id);
        if (session.status().equals("PAUSED") && segment > 0 && Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM realtime_provider_gate WHERE session_id=? AND segment=? AND state='ABORTED') AND NOT EXISTS(SELECT 1 FROM realtime_provider_gate WHERE session_id=? AND segment=?)", Boolean.class, id, segment-1, id, segment))) return session;
        if (!session.status().equals("ACTIVE") || db.update("UPDATE realtime_provider_gate SET state='ABORTED' WHERE session_id=? AND segment=? AND state='NOT_STARTED'", id, segment) != 1) throw conflict("会话费用待核实，无法释放预留");
        credits.releaseIfPresent("realtime:" + id + ":" + segment);
        boolean invalidateDiagnosis = localDiagnosis != null && "DIAGNOSIS".equals(session.purpose());
        db.update("UPDATE realtime_sessions SET status='PAUSED',segment=segment+1,diagnosis_epoch=diagnosis_epoch+?,updated_at=now() WHERE id=?",
                invalidateDiagnosis ? 1 : 0, id);
        return read(accountId, id, false);
    }
    private void lockDiagnosisOperation(UUID operation) {
        if (operation == null) throw new IllegalArgumentException("invalid operation");
        db.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", Object.class, "diagnosis-operation:" + operation);
    }
    /** Call inside the same transaction as the recovery completion. */
    @Transactional
    public void authorizeDiagnosisRecovery(long accountId, UUID id, UUID operation, long epoch) {
        if (epoch < 0) throw new IllegalArgumentException("invalid epoch");
        lockDiagnosisOperation(operation);
        SessionView current;
        try { current = read(accountId, id, true); }
        catch (org.springframework.web.server.ResponseStatusException error) {
            if (error.getStatusCode().value() == 404) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.GONE, "诊断恢复已失效");
            throw error;
        }
        var rows = db.queryForList("SELECT account_id,session_id,epoch,cancelled FROM diagnosis_operations WHERE operation_id=?", operation);
        if (!current.purpose().equals("DIAGNOSIS") || rows.isEmpty()) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.GONE, "诊断恢复已失效");
        var row = rows.getFirst();
        long actual = db.queryForObject("SELECT diagnosis_epoch FROM realtime_sessions WHERE id=?", Long.class, id);
        if (((Number) row.get("account_id")).longValue() != accountId || !id.equals(row.get("session_id"))
            || row.get("epoch") == null || ((Number) row.get("epoch")).longValue() != epoch
            || actual != epoch || Boolean.TRUE.equals(row.get("cancelled"))) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.GONE, "诊断恢复已失效");
    }
    @Transactional
    public long registerDiagnosisOperation(long accountId, UUID id, UUID operation) {
        lockDiagnosisOperation(operation);
        var current = read(accountId, id, true);
        var rows = db.queryForList("SELECT account_id,session_id,epoch,cancelled FROM diagnosis_operations WHERE operation_id=?", operation);
        if (!rows.isEmpty()) {
            var row = rows.getFirst();
            if (((Number) row.get("account_id")).longValue() != accountId || !id.equals(row.get("session_id")) || Boolean.TRUE.equals(row.get("cancelled"))) throw conflict("诊断已变更");
            return ((Number) row.get("epoch")).longValue();
        }
        if (!current.purpose().equals("DIAGNOSIS") || !current.status().equals("ACTIVE")) throw conflict("诊断已变更");
        long epoch = db.queryForObject("SELECT diagnosis_epoch FROM realtime_sessions WHERE id=?", Long.class, id);
        if (Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM diagnosis_operations WHERE session_id=? AND epoch=? AND NOT cancelled)", Boolean.class, id, epoch))) throw conflict("诊断已变更");
        db.update("INSERT INTO diagnosis_operations(operation_id,session_id,account_id,epoch) VALUES (?,?,?,?)", operation, id, accountId, epoch);
        return epoch;
    }
    @Transactional
    public boolean cancelDiagnosisOperation(long accountId, UUID id, UUID operation) {
        lockDiagnosisOperation(operation);
        var current = read(accountId, id, true);
        if (!current.purpose().equals("DIAGNOSIS")) throw conflict("诊断已变更");
        var rows = db.queryForList("SELECT account_id,session_id,epoch,cancelled FROM diagnosis_operations WHERE operation_id=?", operation);
        if (rows.isEmpty()) {
            db.update("INSERT INTO diagnosis_operations(operation_id,session_id,account_id,cancelled) VALUES (?,?,?,true)", operation, id, accountId);
            return true;
        }
        var row = rows.getFirst();
        if (((Number) row.get("account_id")).longValue() != accountId || !id.equals(row.get("session_id"))) throw conflict("诊断已变更");
        if (Boolean.TRUE.equals(row.get("cancelled"))) return true;
        long epoch = ((Number) row.get("epoch")).longValue();
        long actual = db.queryForObject("SELECT diagnosis_epoch FROM realtime_sessions WHERE id=?", Long.class, id);
        if (actual == epoch) {
            if (Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM diagnosis_reports WHERE session_id=?)", Boolean.class, id))) return false;
            if (localDiagnosis != null && "ACTIVE".equals(current.status())
                    && Boolean.TRUE.equals(db.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM realtime_provider_gate g JOIN realtime_sessions s
                            ON s.id=g.session_id AND s.segment=g.segment
                            WHERE s.id=? AND s.local_synthetic AND g.state='NOT_STARTED')
                        """, Boolean.class, id)))
                abortBeforeProvider(accountId, id);
            else db.update("UPDATE realtime_sessions SET diagnosis_epoch=diagnosis_epoch+1 WHERE id=?", id);
        }
        db.update("UPDATE diagnosis_operations SET cancelled=true WHERE operation_id=?", operation);
        return true;
    }
    @Transactional
    public void cancelDiagnosisEpoch(long accountId, UUID id, long epoch) {
        if (epoch < 0) throw new IllegalArgumentException("invalid epoch");
        var current = read(accountId, id, true);
        long actual = db.queryForObject("SELECT diagnosis_epoch FROM realtime_sessions WHERE id=?", Long.class, id);
        if (!current.purpose().equals("DIAGNOSIS")) throw conflict("诊断已变更");
        if (actual > 0 && actual - 1 == epoch) return; // Retry after a lost cancellation response.
        if (actual != epoch || Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM diagnosis_reports WHERE session_id=?)", Boolean.class, id)))
            throw conflict("诊断已变更");
        db.update("UPDATE realtime_sessions SET diagnosis_epoch=diagnosis_epoch+1 WHERE id=?", id);
    }
    @Transactional
    public SessionView finishDiagnosisAtEpoch(long accountId, UUID id, String requestId, long epoch) {
        if (epoch < 0) throw new IllegalArgumentException("invalid epoch");
        var current = read(accountId, id, true);
        long actual = db.queryForObject("SELECT diagnosis_epoch FROM realtime_sessions WHERE id=?", Long.class, id);
        if (!current.purpose().equals("DIAGNOSIS") || actual != epoch) throw conflict("诊断已变更");
        return finish(accountId, id, requestId);
    }
    @Transactional
    public SessionView finish(long accountId, UUID id, String requestId) {
        valid(requestId);
        var current = read(accountId, id, true);
        if (current.status().equals("COMPLETED")) {
            String previous = db.queryForObject("SELECT finish_request FROM realtime_sessions WHERE id = ?", String.class, id);
            if (!requestId.equals(previous)) throw conflict("会话已结束");
            return current;
        }
        if (current.status().equals("ACTIVE")) {
            int segment = db.queryForObject("SELECT segment FROM realtime_sessions WHERE id = ?", Integer.class, id);
            String reservation = "realtime:" + id + ":" + segment;
            // Learning bills a newly generated text lesson at admission. Saving or replaying a note is free.
            if (current.purpose().equals("LEARNING")) credits.releaseIfPresent(reservation);
            else credits.settleAi(reservation);
        }
        db.update("UPDATE realtime_sessions SET status = 'COMPLETED', finish_request = ?, updated_at = now() WHERE id = ?", requestId, id);
        return read(accountId, id, false);
    }
}
