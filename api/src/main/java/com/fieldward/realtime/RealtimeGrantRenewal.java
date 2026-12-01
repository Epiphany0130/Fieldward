package com.fieldward.realtime;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class RealtimeGrantRenewal {
    private final JdbcTemplate db;
    private final RealtimeSessionService sessions;
    private final RealtimeAuthorization authorization;
    RealtimeGrantRenewal(JdbcTemplate db, RealtimeSessionService sessions, RealtimeAuthorization authorization) {
        this.db = db; this.sessions = sessions; this.authorization = authorization;
    }
    @Transactional
    public String renew(long account, UUID session, String oldGrant) {
        if (oldGrant == null || !authorization.verify(oldGrant, account, session))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        sessions.heartbeat(account, session); // Locks the session until this transaction commits.
        if (!authorization.verify(oldGrant, account, session)) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        String hash;
        byte[] body = java.util.Base64.getUrlDecoder().decode(oldGrant.split("\\.", -1)[0]);
        long oldExpiry = Long.parseLong(new String(body, StandardCharsets.UTF_8).split(":", -1)[2]);
        try { hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        UUID nonce = UUID.randomUUID();
        long expiry = authorization.renewalExpiry();
        db.update("INSERT INTO realtime_grant_renewals(grant_hash,session_id,account_id,nonce,expires_at,old_expires_at) VALUES (?,?,?,?,?,?) ON CONFLICT DO NOTHING", hash, session, account, nonce, expiry, oldExpiry);
        var row = db.queryForMap("SELECT session_id,account_id,nonce,expires_at FROM realtime_grant_renewals WHERE grant_hash=?", hash);
        if (!session.equals(row.get("session_id")) || ((Number) row.get("account_id")).longValue() != account)
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        return authorization.issue(account, session, ((Number) row.get("expires_at")).longValue(), (UUID) row.get("nonce"));
    }
    /** Delete a limited batch well after old grants expire, using the verifier's clock. */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString="${fieldward.realtime.renewal-cleanup-interval-ms:60000}", initialDelayString="${fieldward.realtime.renewal-cleanup-initial-delay-ms:60000}")
    @Transactional
    public int cleanupExpired() {
        return db.update("DELETE FROM realtime_grant_renewals WHERE grant_hash IN (SELECT grant_hash FROM realtime_grant_renewals WHERE old_expires_at < ? ORDER BY old_expires_at LIMIT 100 FOR UPDATE SKIP LOCKED)", authorization.nowEpoch() - 600);
    }
}
