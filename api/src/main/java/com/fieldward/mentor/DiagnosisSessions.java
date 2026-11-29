package com.fieldward.mentor;

import com.fieldward.realtime.RealtimeSessionService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Creates a diagnosis session and binds its direction in the same transaction. */
@Service
public class DiagnosisSessions {
    private final RealtimeSessionService sessions;
    private final DiagnosisReports reports;
    private final org.springframework.jdbc.core.JdbcTemplate db;

    DiagnosisSessions(RealtimeSessionService sessions, DiagnosisReports reports, org.springframework.jdbc.core.JdbcTemplate db) {
        this.sessions = sessions;
        this.reports = reports;
        this.db = db;
    }

    @Transactional
    public RealtimeSessionService.SessionView start(long account, String direction, String mode, String request) {
        // Realtime starts acquire the request lock before taking account locks.
        sessions.lockStartRequest(request);
        // Direction changes lock the account first. This also covers retries of
        // pre-existing unbound sessions, which do not acquire an INSERT FK lock.
        if (db.query("SELECT id FROM accounts WHERE id=? FOR UPDATE", (r,n) -> r.getLong(1), account).isEmpty())
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND, "账号不存在");
        var session = sessions.start(account, "DIAGNOSIS", mode, request);
        reports.bind(account, session.id(), direction);
        return session;
    }
}
