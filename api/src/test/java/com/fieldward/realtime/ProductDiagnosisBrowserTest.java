package com.fieldward.realtime;

import com.fieldward.PostgresIntegrationTest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in Chrome journey with a real session cookie, CSRF checks, and an isolated PostgreSQL database. */
@EnabledIfSystemProperty(named = "fieldward.browser-product", matches = "true")
@ActiveProfiles("local-diagnosis")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "server.servlet.session.cookie.secure=false",
        "fieldward.admin.email=", "fieldward.admin.password=", "fieldward.mentor.api-key=",
        "fieldward.jobs.lever-china-enabled=false", "fieldward.jobs.lever-wing-enabled=false"})
class ProductDiagnosisBrowserTest extends PostgresIntegrationTest {
    private static final String SERVICE_SECRET = UUID.randomUUID().toString() + UUID.randomUUID();
    @LocalServerPort int port;
    @TempDir Path temp;
    @Autowired JdbcTemplate db;
    @Autowired PasswordEncoder passwords;

    @DynamicPropertySource
    static void localServiceCredential(DynamicPropertyRegistry properties) {
        properties.add("fieldward.realtime.secret", () -> SERVICE_SECRET);
    }

    @Test void studentOpensDiagnosisFromWorkspaceAndCompletesOneBilledTurn() throws Exception {
        var email = UUID.randomUUID() + "@test.invalid";
        var password = UUID.randomUUID().toString();
        long owner = db.queryForObject("""
                INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?, 'Synthetic', ?, 'STUDENT') RETURNING id
                """, Long.class, email, passwords.encode(password));
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{\"profile\":{\"name\":\"Synthetic\"}}')", owner);
        db.update("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1)", owner);
        long assessment = db.queryForObject("""
                INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt,report)
                VALUES (?,1,'java-backend',?,'READY',1,
                    '{"stage":"LEARNING","coreCovered":false,"interviewThreshold":60,"sourceQuality":"READABLE",
                      "skills":[],"roadmap":[],"analysisVersion":4,"topicSuggestions":{}}') RETURNING id
                """, Long.class, owner, "a".repeat(64));
        db.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?)", owner, assessment);
        var probe = Path.of("..", "realtime-service", "browser-test", "product-diagnosis-e2e.mjs");
        var command = new ProcessBuilder("node", probe.toAbsolutePath().toString(), Integer.toString(port));
        command.environment().put("FIELDWARD_REALTIME_SECRET", SERVICE_SECRET);
        command.environment().put("FIELDWARD_TEST_EMAIL", email);
        command.environment().put("FIELDWARD_TEST_PASSWORD", password);
        var output = temp.resolve("browser.log");
        var child = command.redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertThat(child.waitFor(90, TimeUnit.SECONDS)).as("product browser timed out").isTrue();
            assertThat(child.exitValue()).as("product browser journey: %s", Files.readString(output)).isZero();
        } finally {
            if (child.isAlive()) {
                var descendants = child.descendants().toList();
                child.destroyForcibly();
                descendants.forEach(ProcessHandle::destroyForcibly);
                child.waitFor();
            }
        }
        UUID session = db.queryForObject("""
                SELECT session_id FROM diagnosis_creation_intents WHERE account_id=? AND state='CONSUMED'
                    AND direction_id='java-backend' AND mode='PHONE'
                """, UUID.class, owner);
        assertThat(db.queryForObject("SELECT status FROM realtime_sessions WHERE id=? AND account_id=?", String.class, session, owner)).isEqualTo("COMPLETED");
        assertThat(db.queryForObject("SELECT report->>'summary' FROM diagnosis_reports WHERE account_id=? AND session_id=?", String.class, owner, session))
                .isEqualTo("本地合成诊断已完成，能力仍待验证。");
        assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE request_id=?", String.class, "realtime:" + session + ":0")).isEqualTo("SETTLED");
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'", Integer.class, owner)).isOne();
    }
}
