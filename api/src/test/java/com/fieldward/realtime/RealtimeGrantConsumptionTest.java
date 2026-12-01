package com.fieldward.realtime;

import com.fieldward.PostgresIntegrationTest;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.*;

@org.springframework.boot.test.context.SpringBootTest(properties="fieldward.realtime.secret=01234567890123456789012345678901")
class RealtimeGrantConsumptionTest extends PostgresIntegrationTest {
    @Autowired RealtimeGrantConsumption consumption;
    @Autowired RealtimeSessionService sessions;
    @Autowired RealtimeAuthorization auth;
    @Autowired JdbcTemplate db;

    @Test void expiredConsumptionCleanupIsBoundedAndRetainsValidGrants() {
        long account = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'Test','hash','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid");
        var session = sessions.start(account, "INTERVIEW", "PHONE", UUID.randomUUID().toString());
        String valid = auth.issue(account, session.id());
        consumption.consume(account, session.id(), valid);
        for (int i = 0; i < 101; i++) db.update("INSERT INTO realtime_consumed_grants(grant_hash,session_id,account_id,expires_at) VALUES (?,?,?,?)", String.format("%064d",i),session.id(),account,1);
        assertThat(consumption.cleanupExpired()).isEqualTo(100);
        assertThatThrownBy(() -> consumption.consume(account, session.id(), valid)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(consumption.cleanupExpired()).isEqualTo(1);
    }

    @Test void sameGrantCanBeConsumedOnlyOnceAcrossConcurrentCallers() throws Exception {
        long account = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'Test','hash','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid");
        var session = sessions.start(account, "INTERVIEW", "PHONE", UUID.randomUUID().toString());
        String token = auth.issue(account, session.id());
        var pool = Executors.newFixedThreadPool(2);
        var gate = new java.util.concurrent.CountDownLatch(1);
        try {
            var first = pool.submit(() -> { gate.await(); try { consumption.consume(account, session.id(), token); return true; } catch (org.springframework.web.server.ResponseStatusException e) { return false; } });
            var second = pool.submit(() -> { gate.await(); try { consumption.consume(account, session.id(), token); return true; } catch (org.springframework.web.server.ResponseStatusException e) { return false; } });
            gate.countDown();
            assertThat(java.util.List.of(first.get(), second.get())).containsExactlyInAnyOrder(true, false);
            var parts = token.split("\\.");
            var padded = java.util.Arrays.stream(parts).map(part -> part + "=".repeat((4 - part.length() % 4) % 4)).toArray(String[]::new);
            assertThatThrownBy(() -> consumption.consume(account, session.id(), padded[0] + "." + padded[1])).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
            assertThatThrownBy(() -> consumption.consume(account + 1, session.id(), auth.issue(account, session.id()))).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
            consumption.consume(account, session.id(), auth.issue(account, session.id()));
            sessions.finish(account, session.id(), UUID.randomUUID().toString());
            assertThatThrownBy(() -> consumption.consume(account, session.id(), auth.issue(account, session.id()))).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        } finally { pool.shutdownNow(); }
    }
}
