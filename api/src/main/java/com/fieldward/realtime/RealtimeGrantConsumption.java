package com.fieldward.realtime;

import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Single-use admission across service processes; never store raw grants. */
@Service
class RealtimeGrantConsumption {
    private final JdbcTemplate db;
    private final RealtimeSessionService sessions;
    private final RealtimeAuthorization authorization;
    RealtimeGrantConsumption(JdbcTemplate db, RealtimeSessionService sessions, RealtimeAuthorization authorization) {
        this.db=db; this.sessions=sessions; this.authorization=authorization;
    }
    @Transactional
    public void consume(long account, UUID session, String grant) {
        if (grant == null || !authorization.verify(grant, account, session)) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        sessions.heartbeat(account, session); // Serializes admission with session finish and expiry.
        if (!authorization.verify(grant, account, session)) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        byte[] body = java.util.Base64.getUrlDecoder().decode(grant.split("\\.", -1)[0]);
        long expires = Long.parseLong(new String(body, StandardCharsets.UTF_8).split(":", -1)[2]);
        String hash = hash(body);
        if (db.update("INSERT INTO realtime_consumed_grants(grant_hash,session_id,account_id,expires_at) VALUES (?,?,?,?) ON CONFLICT DO NOTHING", hash, session, account, expires) != 1)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "授权已使用");
    }
    private String hash(byte[] body) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    /** The caller has already verified signature and expiry for this owner and session. */
    void requireAdmitted(long account, UUID session, String verifiedGrant) {
        byte[] body = java.util.Base64.getUrlDecoder().decode(verifiedGrant.split("\\.", -1)[0]);
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM realtime_consumed_grants WHERE grant_hash=? AND account_id=? AND session_id=?)
                """, Boolean.class, hash(body), account, session))) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString="${fieldward.realtime.consumed-cleanup-interval-ms:60000}", initialDelayString="${fieldward.realtime.consumed-cleanup-initial-delay-ms:60000}")
    @Transactional
    public int cleanupExpired() {
        return db.update("DELETE FROM realtime_consumed_grants WHERE grant_hash IN (SELECT grant_hash FROM realtime_consumed_grants WHERE expires_at < ? ORDER BY expires_at LIMIT 100 FOR UPDATE SKIP LOCKED)", authorization.nowEpoch() - 600);
    }
}
