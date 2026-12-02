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

    String requireLocal(long account, UUID id) {
        var local = db.queryForList("""
                SELECT CASE WHEN local_synthetic AND purpose='DIAGNOSIS' THEN mode ELSE 'DENIED' END
                FROM realtime_sessions WHERE id=? AND account_id=?
                """, String.class, id, account);
        if (local.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if ("DENIED".equals(local.getFirst())) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return local.getFirst();
    }

    void recordMedia(UUID session, LocalCallLighting lighting, LocalCallFraming framing) {
        db.update("UPDATE realtime_sessions SET local_diagnosis_lighting=?, local_video_framing=? WHERE id=? AND local_diagnosis_lighting IS NULL",
                lighting.name(),LocalCallFraming.assessedOrUnknown(framing).name(),session);
    }

    LocalDiagnosisExperiment(@Value("${server.address:}") String address, JdbcTemplate db) {
        this.db = db;
        if (!"127.0.0.1".equals(address) && !"::1".equals(address)) {
            throw new IllegalStateException("local-diagnosis requires a loopback server.address");
        }
    }
}
