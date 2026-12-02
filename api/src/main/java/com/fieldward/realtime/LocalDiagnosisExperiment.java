package com.fieldward.realtime;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Present only for an explicitly selected, loopback-bound local experiment. */
@Component
@Profile("local-diagnosis")
final class LocalDiagnosisExperiment {
    private final JdbcTemplate db;

    void requirePhone(long account, UUID id) {
        var local = db.queryForList("""
                SELECT local_synthetic AND purpose='DIAGNOSIS' AND mode='PHONE'
                FROM realtime_sessions WHERE id=? AND account_id=?
                """, Boolean.class, id, account);
        if (local.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (!local.getFirst()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    LocalDiagnosisExperiment(@Value("${server.address:}") String address, JdbcTemplate db) {
        this.db = db;
        if (!"127.0.0.1".equals(address) && !"::1".equals(address)) {
            throw new IllegalStateException("local-diagnosis requires a loopback server.address");
        }
    }
}
