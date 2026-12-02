package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import org.apache.ibatis.session.SqlSession;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CapabilityServiceTest extends PostgresIntegrationTest {
    @Autowired CapabilityService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired Flyway flyway;
    @Autowired SqlSession session;
    @Autowired org.springframework.transaction.support.TransactionTemplate transaction;

    @Test
    @Transactional
    void sharedEvidenceIsPrivateAndSurvivesRouteReplacement() {
        long owner = account("owner");
        long other = account("other");
        var input = new CapabilityService.EvidenceInput("DIAGNOSIS", "session-1", "PASSED");
        var evidence = service.recordEvidence(owner, "sql", input);
        assertThat(evidence.createdAt()).isNotNull();
        assertThat(service.recordEvidence(owner, "sql", input)).isEqualTo(evidence);
        for (String direction : new String[]{"java-backend", "data-engineering"}) {
            var route = service.currentRoute(owner, direction);
            assertThat(route.capabilities()).filteredOn(item -> item.capabilityId().equals("sql"))
                    .singleElement().satisfies(item -> assertThat(item.evidence()).containsExactly(evidence));
            assertThat(service.currentRoute(other, direction).capabilities())
                    .allSatisfy(item -> assertThat(item.evidence()).isEmpty());
        }
        jdbc.update("INSERT INTO career_route_versions (direction_id, version) VALUES ('java-backend',2)");
        // The fixture writes through JDBC outside MyBatis within this rollback-only transaction.
        session.clearCache();
        var updated = service.currentRoute(owner, "java-backend");
        assertThat(updated.version()).isEqualTo(2);
        assertThat(updated.capabilities()).isEmpty();
        assertThat(service.history(owner, "sql")).containsExactly(evidence);
        assertThat(service.history(other, "sql")).isEmpty();
    }

    @Test
    @Transactional
    void routePrioritizesLatestVerifiedNeedsAndKeepsHistoryAndAllItems() {
        long owner = account("route-priority");
        var original = service.currentRoute(owner, "java-backend").capabilities();
        String passed = original.get(0).capabilityId(), pending = original.get(1).capabilityId(), needs = original.get(2).capabilityId();
        service.recordEvidence(owner, passed, new CapabilityService.EvidenceInput("DIAGNOSIS", "p", "PASSED"));
        service.recordEvidence(owner, needs, new CapabilityService.EvidenceInput("LEARNING", "n1", "PASSED"));
        service.recordEvidence(owner, needs, new CapabilityService.EvidenceInput("DIAGNOSIS", "n2", "NEEDS_PRACTICE"));
        service.recordEvidence(owner, needs, new CapabilityService.EvidenceInput("SELF_REPORT", "n3", "PENDING"));
        var route = service.currentRoute(owner, "java-backend").capabilities();
        assertThat(route).extracting(CapabilityService.RouteCapability::capabilityId)
                .containsExactlyInAnyOrderElementsOf(original.stream().map(CapabilityService.RouteCapability::capabilityId).toList());
        assertThat(route.getFirst().capabilityId()).isEqualTo(needs);
        assertThat(route.getLast().capabilityId()).isEqualTo(passed);
        assertThat(route).filteredOn(item -> item.capabilityId().equals(needs)).singleElement()
                .satisfies(item -> { assertThat(item.evidence()).hasSize(3); assertThat(item.currentOutcome()).isEqualTo("NEEDS_PRACTICE"); });
        assertThat(route).filteredOn(item -> item.capabilityId().equals(pending)).singleElement()
                .satisfies(item -> assertThat(item.currentOutcome()).isEqualTo("PENDING"));
        assertThat(route).filteredOn(item -> item.capabilityId().equals(passed)).singleElement()
                .satisfies(item -> assertThat(item.currentOutcome()).isEqualTo("PASSED"));
    }

    @Test
    @Transactional
    void trustedPassingEvidenceIsEnqueuedOnceForResumeUpdates() {
        long owner = account("resume-verified-queue");
        for (String source : new String[]{"LEARNING", "DIAGNOSIS", "INTERVIEW"}) {
            var input = new CapabilityService.EvidenceInput(source, "verified-" + source, "PASSED");
            var evidence = service.recordEvidence(owner, "sql", input);
            service.recordEvidence(owner, "sql", input);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM resume_evidence_outbox WHERE account_id=? AND evidence_id=?", Integer.class, owner, evidence.id())).isEqualTo(1);
        }
        var fail = service.recordEvidence(owner, "sql", new CapabilityService.EvidenceInput("INTERVIEW", "fail", "NEEDS_PRACTICE"));
        var pending = service.recordEvidence(owner, "sql", new CapabilityService.EvidenceInput("SELF_REPORT", "self", "PENDING"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM resume_evidence_outbox WHERE evidence_id IN (?,?)", Integer.class, fail.id(), pending.id())).isZero();
    }

    @Test
    void retryDoesNotWaitOnExistingOutboxRowHeldByWorker() throws Exception {
        long owner = account("resume-enqueue-lock");
        var input = new CapabilityService.EvidenceInput("LEARNING", "locked", "PASSED");
        var evidence = service.recordEvidence(owner, "sql", input);
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            transaction.executeWithoutResult(status -> {
                jdbc.queryForList("SELECT evidence_id FROM resume_evidence_outbox WHERE account_id=? AND evidence_id=? FOR UPDATE", owner, evidence.id());
                try {
                    var result = pool.submit(() -> service.recordEvidence(owner, "sql", input));
                    assertThat(result.get(3, java.util.concurrent.TimeUnit.SECONDS).id()).isEqualTo(evidence.id());
                } catch (Exception e) { throw new RuntimeException(e); }
            });
        } finally { pool.shutdownNow(); jdbc.update("DELETE FROM accounts WHERE id=?", owner); }
    }

    @Test
    @Transactional
    void evidenceSourceCannotBeRewrittenOrSelfVerified() {
        long owner = account("retry");
        var input = new CapabilityService.EvidenceInput("LEARNING", "exercise-1", "PASSED");
        var original = service.recordEvidence(owner, "sql", input);
        assertThatThrownBy(() -> service.recordEvidence(owner, "sql",
                new CapabilityService.EvidenceInput("LEARNING", "exercise-1", "NEEDS_PRACTICE")))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.recordEvidence(owner, "sql",
                new CapabilityService.EvidenceInput("SELF_REPORT", "claim", "PASSED")))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(service.history(owner, "sql")).containsExactly(original);
    }

    @Test
    @Transactional
    void repeatedMigrationPreservesSeedAndSeparatesUnrelatedModules() {
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        long owner = account("migration-catalog");
        for (var direction : CareerCatalog.DIRECTIONS) {
            assertThat(service.currentRoute(owner, direction.id()).capabilities())
                    .extracting(CapabilityService.RouteCapability::title)
                    .containsExactlyElementsOf(direction.skills().stream().map(CareerCatalog.Skill::title).toList());
        }
        assertThat(service.currentRoute(owner, "software-testing").capabilities())
                .extracting(CapabilityService.RouteCapability::capabilityId).doesNotContainAnyElementsOf(
                        service.currentRoute(owner, "harmony-app").capabilities().stream()
                                .map(CapabilityService.RouteCapability::capabilityId).toList());
    }

    private long account(String name) {
        return jdbc.queryForObject("""
                INSERT INTO accounts (email, display_name, password_hash, role)
                VALUES (?, ?, 'fixture', 'STUDENT') RETURNING id
                """, Long.class, name + "@test.invalid", name);
    }
}
