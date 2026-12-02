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
@ActiveProfiles({"local-diagnosis","local-interview"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "server.servlet.session.cookie.secure=false",
        "fieldward.admin.email=", "fieldward.admin.password=", "fieldward.mentor.api-key=",
        "fieldward.jobs.sync-initial-delay-ms=86400000", "fieldward.jobs.lever-china-enabled=true", "fieldward.jobs.lever-wing-enabled=false"})
class ProductDiagnosisBrowserTest extends PostgresIntegrationTest {
    private static final String SERVICE_SECRET = UUID.randomUUID().toString() + UUID.randomUUID();
    @LocalServerPort int port;
    @TempDir Path temp;
    @Autowired JdbcTemplate db;
    @Autowired PasswordEncoder passwords;

    @DynamicPropertySource
    static void localServiceCredential(DynamicPropertyRegistry properties) {
        properties.add("fieldward.realtime.secret", () -> SERVICE_SECRET);
        properties.add("fieldward.realtime.interview-fixtures", () -> Boolean.getBoolean("fieldward.browser-mimo-fixtures"));
        properties.add("fieldward.realtime.diagnosis-fixtures", () -> Boolean.getBoolean("fieldward.browser-mimo-fixtures"));
    }

    @Test
    @EnabledIfSystemProperty(named="fieldward.browser-mimo-fixtures", matches="true")
    void studentCompletesAdaptiveDiagnosisUsingFictionalSpeech() throws Exception {
        runStudentJourney("fixture-diagnosis");
    }

    @Test void studentOpensDiagnosisFromWorkspaceAndCompletesOneBilledTurn() throws Exception {
        runStudentJourney("diagnosis");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"fixture-interview","fixture-video-interview"})
    @EnabledIfSystemProperty(named="fieldward.browser-mimo-fixtures", matches="true")
    void studentReviewsAdaptiveInterviewWithFictionalSpeech(String scenario) throws Exception {
        runStudentJourney(scenario);
    }

    @Test void studentCompletesJobInterviewAndOpensQuestionReview() throws Exception {
        runStudentJourney("interview");
    }

    @Test void studentRetriesDeniedCameraAndCompletesVideoInterviewWithLightingAdvice() throws Exception {
        runStudentJourney("video-interview");
    }

    @Test void studentResumesCheckpointAfterSocketLossAndRelogin() throws Exception {
        runStudentJourney("paused-diagnosis");
    }

    @Test void studentChoosesVideoDiagnosisAndReadsLightingAdviceInTheReport() throws Exception {
        runStudentJourney("video-diagnosis");
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="FIELDWARD_TEST_MOBILE", matches="1")
    void mobileStudentReadsVideoDiagnosisReport() throws Exception {
        runStudentJourney("video-diagnosis-mobile");
    }

    private void runStudentJourney(String scenario) throws Exception {
        boolean interview = scenario.endsWith("interview");
        boolean videoDiagnosis = scenario.startsWith("video-diagnosis");
        var email = UUID.randomUUID() + "@test.invalid";
        var password = UUID.randomUUID().toString();
        long owner = db.queryForObject("""
                INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?, 'Synthetic', ?, 'STUDENT') RETURNING id
                """, Long.class, email, passwords.encode(password));
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{\"profile\":{\"name\":\"Synthetic\"}}')", owner);
        if (scenario.startsWith("fixture-")) {
            db.update("""
                    UPDATE resume_versions SET content='{"profile":{"name":"合成学生"},"experiences":[{"type":"PROJECT",
                      "context":"虚构练习：用 Spring Boot 实现订单查询与创建接口，练习参数校验和数据库索引。"}]}'
                    WHERE account_id=?
                    """, owner);
        }
        db.update("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1)", owner);
        long assessment = db.queryForObject("""
                INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt,report)
                VALUES (?,1,'java-backend',?,'READY',1,
                    '{"stage":"LEARNING","coreCovered":false,"interviewThreshold":60,"sourceQuality":"READABLE",
                      "skills":[],"roadmap":[],"analysisVersion":4,"topicSuggestions":{}}') RETURNING id
                """, Long.class, owner, "a".repeat(64));
        db.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?)", owner, assessment);
        if (interview) {
            db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('lever-weride','测试来源',true) ON CONFLICT(id) DO UPDATE SET authorized=true");
            long job = db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('lever-weride',?) RETURNING id", Long.class, UUID.randomUUID().toString());
            db.update("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'后端实习合成岗位','Java and SQL','https://jobs.lever.co/weride/test')",job);
        }
        var probe = Path.of("..", "realtime-service", "browser-test", "product-diagnosis-e2e.mjs");
        var command = new ProcessBuilder("node", probe.toAbsolutePath().toString(), Integer.toString(port), scenario);
        command.environment().put("FIELDWARD_REALTIME_SECRET", SERVICE_SECRET);
        command.environment().put("FIELDWARD_TEST_EMAIL", email);
        command.environment().put("FIELDWARD_TEST_PASSWORD", password);
        if ("paused-diagnosis".equals(scenario) || videoDiagnosis) {
            String otherEmail = UUID.randomUUID()+"@test.invalid";
            long other = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'Other',?,'STUDENT') RETURNING id",Long.class,otherEmail,passwords.encode(password));
            db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) SELECT ?,version,draft_revision,content FROM resume_versions WHERE account_id=?",other,owner);
            db.update("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1)",other);
            long secondTarget = db.queryForObject("""
                    INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt,report)
                    SELECT ?,resume_version,direction_id,source_digest,status,attempt,report FROM career_assessments WHERE id=? RETURNING id
                    """,Long.class,other,assessment);
            db.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?)",other,secondTarget);
            command.environment().put("FIELDWARD_OTHER_TEST_EMAIL",otherEmail);
        }
        if (interview && scenario.startsWith("fixture-")) {
            // Retain anonymous supplier counts after browser temp directories are cleaned, including failed runs.
            var journal=Files.createTempDirectory(Path.of("target"),"interview-usage-").toAbsolutePath().resolve("usage.sqlite");
            command.environment().put("FIELDWARD_INTERVIEW_USAGE_JOURNAL",journal.toString());
            System.out.println("Interview fixture usage journal " + journal);
        }
        var output = temp.resolve("browser.log");
        var child = command.redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertThat(child.waitFor(scenario.startsWith("fixture-") ? 150 : 90, TimeUnit.SECONDS)).as("product browser timed out").isTrue();
            assertThat(child.exitValue()).as("product browser journey: %s", Files.readString(output)).isZero();
        } finally {
            if (child.isAlive()) {
                var descendants = child.descendants().toList();
                child.destroyForcibly();
                descendants.forEach(ProcessHandle::destroyForcibly);
                child.waitFor();
            }
        }
        if ("video-interview".equals(scenario)) {
            assertThat(db.queryForObject("""
                    SELECT r.report->>'summary' FROM interview_reports r JOIN realtime_sessions s ON s.id=r.session_id
                    WHERE s.account_id=? AND s.mode='VIDEO' AND s.status='COMPLETED'
                    """,String.class,owner)).contains("画面建议","单帧亮度");
            assertThat(db.queryForObject("""
                    SELECT count(*) FROM realtime_sessions s JOIN credit_reservations r ON r.request_id='realtime:'||s.id||':0'
                    WHERE s.account_id=? AND s.mode='VIDEO' AND s.status='PAUSED' AND r.status='RELEASED'
                    """,Integer.class,owner)).isOne();
        }
        if (scenario.startsWith("fixture-") && interview) {
            var report=db.queryForMap("SELECT report, findings FROM interview_reports WHERE account_id=?",owner);
            assertThat(report.get("report").toString()).contains("2 题已关联回答要点").doesNotContain("data:audio","transcript");
            assertThat(report.get("findings").toString()).isEqualTo("[]");
            assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,owner)).isOne();
            return;
        }
        if (interview) {
            assertThat(db.queryForObject("SELECT r.report->>'target' FROM interview_reports r JOIN interview_session_context c ON c.session_id=r.session_id WHERE r.account_id=? AND c.resume_version=1 AND c.job_version_id IS NOT NULL", String.class, owner)).isEqualTo("后端实习合成岗位");
            assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=? AND source_type='INTERVIEW'",Integer.class,owner)).isZero();
            assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,owner)).isOne();
            return;
        }
        if ("paused-diagnosis".equals(scenario) || videoDiagnosis) {
            var ids = db.queryForList("SELECT id FROM realtime_sessions WHERE account_id=? AND status='COMPLETED' AND revision=2", UUID.class, owner);
            assertThat(ids).hasSize(1);
            assertThat(db.queryForObject("SELECT report->'findings'->0->>'highlight' FROM diagnosis_reports WHERE session_id=?",String.class,ids.getFirst()))
                    .contains("练习项目介绍与个人职责说明");
            assertThat(db.queryForObject("SELECT count(*) FROM realtime_sessions WHERE account_id=?",Integer.class,owner)).isEqualTo(videoDiagnosis ? 2 : 1);
            assertThat(db.queryForObject("SELECT count(*) FROM diagnosis_reports WHERE account_id=? AND session_id=?",Integer.class,owner,ids.getFirst())).isOne();
            var session = ids.getFirst();
            var reservations = db.queryForList("SELECT status FROM credit_reservations WHERE account_id=? AND request_id LIKE ? ORDER BY request_id",
                    String.class,owner,"realtime:"+session+":%");
            if (videoDiagnosis) {
                assertThat(reservations).containsExactly("RELEASED","RELEASED","RELEASED","SETTLED");
                assertThat(db.queryForObject("SELECT mode FROM realtime_sessions WHERE id=?",String.class,session)).isEqualTo("VIDEO");
                assertThat(db.queryForObject("SELECT report->>'presentation' FROM diagnosis_reports WHERE session_id=?",String.class,session)).contains("单帧亮度","肩");
                assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=? AND outcome<>'PENDING'",Integer.class,owner)).isZero();
                assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='ACTIVE'",Integer.class,owner)).isZero();
            } else assertThat(reservations).containsExactly("RELEASED","RELEASED","SETTLED");
            assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'", Integer.class, owner)).isOne();
            return;
        }
        if ("fixture-diagnosis".equals(scenario)) {
            var report = db.queryForMap("""
                    SELECT jsonb_array_length(report->'findings') AS focused, jsonb_array_length(report->'pending') AS pending,
                      jsonb_array_length(report->'routeTasks') AS tasks, report->'findings' AS findings
                    FROM diagnosis_reports WHERE account_id=?
                    """, owner);
            System.out.println(Files.readString(output));
            assertThat((Integer)report.get("focused")).isBetween(1,3);
            assertThat((Integer)report.get("pending")).isGreaterThan((Integer)report.get("focused"));
            assertThat((Integer)report.get("tasks")).isPositive();
            assertThat(report.get("findings").toString()).contains("待核验","第");
            assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,owner)).isOne();
            return;
        }
        UUID session = db.queryForObject("""
                SELECT session_id FROM diagnosis_creation_intents WHERE account_id=? AND state='CONSUMED'
                    AND direction_id='java-backend' AND mode=? AND session_id IN (SELECT id FROM realtime_sessions WHERE status='COMPLETED')
                """, UUID.class, owner, videoDiagnosis ? "VIDEO" : "PHONE");
        assertThat(db.queryForObject("SELECT status FROM realtime_sessions WHERE id=? AND account_id=?", String.class, session, owner)).isEqualTo("COMPLETED");
        assertThat(db.queryForObject("SELECT report->>'summary' FROM diagnosis_reports WHERE account_id=? AND session_id=?", String.class, owner, session))
                .isEqualTo("本地合成诊断已完成，能力仍待验证。");
        assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE request_id=?", String.class, "realtime:" + session + ":0")).isEqualTo("SETTLED");
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'", Integer.class, owner)).isOne();
    }
}
