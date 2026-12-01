package com.fieldward.realtime;

import com.fieldward.PostgresIntegrationTest;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.*;

@org.springframework.boot.test.context.SpringBootTest(properties="fieldward.realtime.secret=01234567890123456789012345678901")
class RealtimeGrantRenewalTest extends PostgresIntegrationTest {
    @Autowired RealtimeGrantRenewal renewal;
    @Autowired RealtimeSessionService sessions;
    @Autowired JdbcTemplate db;
    @Autowired RealtimeAuthorization authorization;
    @Test void cleanupIsBoundedAndKeepsStillValidAuthorizations() {
        long account = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'Test','hash','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid");
        var session = sessions.start(account, "INTERVIEW", "PHONE", UUID.randomUUID().toString());
        String old = authorization.issue(account, session.id());
        String result = renewal.renew(account, session.id(), old);
        for (int i = 0; i < 101; i++) db.update("INSERT INTO realtime_grant_renewals(grant_hash,session_id,account_id,nonce,expires_at,old_expires_at) VALUES (?,?,?,?,?,?)", String.format("%064d",i),session.id(),account,UUID.randomUUID(),1,1);
        assertThat(renewal.cleanupExpired()).isEqualTo(100);
        assertThat(renewal.renew(account, session.id(), old)).isEqualTo(result);
        assertThat(renewal.cleanupExpired()).isEqualTo(1);
    }
    @Test void retriesAndConcurrentRenewalsReturnOneTokenAndFinishedSessionsCannotRenew() throws Exception {
        long account = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'Test','hash','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid");
        var session = sessions.start(account, "INTERVIEW", "PHONE", UUID.randomUUID().toString());
        String old = authorization.issue(account, session.id());
        assertThatThrownBy(() -> renewal.renew(account + 1, session.id(), old)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> renewal.renew(account, UUID.randomUUID(), old)).isInstanceOf(RuntimeException.class);
        var pool = Executors.newFixedThreadPool(2);
        var gate = new java.util.concurrent.CountDownLatch(1);
        try {
            var one = pool.submit(() -> { gate.await(); return renewal.renew(account, session.id(), old); });
            var two = pool.submit(() -> { gate.await(); return renewal.renew(account, session.id(), old); });
            gate.countDown();
            String first = one.get();
            assertThat(two.get()).isEqualTo(first);
            assertThat(renewal.renew(account, session.id(), old)).isEqualTo(first);
            var parts = old.split("\\.");
            var padded = java.util.Arrays.stream(parts).map(part -> part + "=".repeat((4 - part.length() % 4) % 4)).toArray(String[]::new);
            assertThat(renewal.renew(account, session.id(), padded[0] + "." + padded[1])).isEqualTo(first);
            assertThat(authorization.verify(first, account, session.id())).isTrue();
            assertThat(db.queryForObject("SELECT count(*) FROM realtime_grant_renewals WHERE session_id=?", Integer.class, session.id())).isEqualTo(1);
            sessions.finish(account, session.id(), UUID.randomUUID().toString());
            assertThatThrownBy(() -> renewal.renew(account, session.id(), old)).isInstanceOf(RuntimeException.class);
        } finally { pool.shutdownNow(); }
    }
}
