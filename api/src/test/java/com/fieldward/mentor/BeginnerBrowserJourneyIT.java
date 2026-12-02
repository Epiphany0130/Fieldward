package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Explicit browser acceptance: mvn -f api/pom.xml -Dtest=BeginnerBrowserJourneyIT test. */
@ActiveProfiles("local-diagnosis")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "server.address=127.0.0.1", "server.servlet.session.cookie.secure=false",
    "fieldward.admin.email=", "fieldward.admin.password=", "fieldward.mentor.api-key=",
    "fieldward.jobs.sync-initial-delay-ms=86400000", "fieldward.jobs.lever-china-enabled=true",
    "fieldward.jobs.lever-wing-enabled=false"})
class BeginnerBrowserJourneyIT extends PostgresIntegrationTest {
    private static final String SECRET = UUID.randomUUID().toString() + UUID.randomUUID();
    @DynamicPropertySource static void configure(DynamicPropertyRegistry properties) {
        properties.add("fieldward.realtime.secret", () -> SECRET);
    }
    @LocalServerPort int port;
    @TempDir Path temp;
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    @MockitoBean MentorModel model;

    @Test void newStudentLearnsChoosesDirectionCompletesDiagnosisAndSeesEvidenceBasedScores() throws Exception {
        String email = UUID.randomUUID() + "@test.invalid";
        String password = UUID.randomUUID().toString();
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('lever-weride','测试来源',true) ON CONFLICT(id) DO UPDATE SET authorized=true");
        job("合成数据实习","SQL");
        job("合成后端实习","SQL；Python");
        when(model.available()).thenReturn(true);
        doAnswer(call -> {
            MentorModel.Delta sink = call.getArgument(1);
            sink.accept("COUNT(*) 可以统计行数。");
            return null;
        }).when(model).stream(anyList(), any(), any(), any());
        when(model.completeJson(anyString(), any(), anyInt(), any(), any())).thenAnswer(call -> reply(call.getArgument(1)));

        var driver = Path.of("..", "realtime-service", "browser-test", "product-diagnosis-e2e.mjs").toAbsolutePath();
        var command = new ProcessBuilder("node", driver.toString(), Integer.toString(port), "beginner");
        command.environment().put("FIELDWARD_TEST_EMAIL", email);
        command.environment().put("FIELDWARD_TEST_PASSWORD", password);
        command.environment().put("FIELDWARD_REALTIME_SECRET", SECRET);
        Path output = temp.resolve("browser.log");
        Process child = command.redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertThat(child.waitFor(110, TimeUnit.SECONDS)).as("Chrome journey timed out").isTrue();
            assertThat(child.exitValue()).as("Chrome journey: %s", Files.readString(output)).isZero();
        } finally {
            if (child.isAlive()) {
                var descendants = child.descendants().toList();
                child.destroyForcibly();
                descendants.forEach(ProcessHandle::destroyForcibly);
                child.waitFor();
            }
        }
        long owner = db.queryForObject("SELECT id FROM accounts WHERE email=? AND role='STUDENT'", Long.class, email);
        assertThat(db.queryForObject("SELECT content->'education'->>'school' FROM resume_versions WHERE account_id=? AND version=1", String.class, owner)).isEqualTo("合成大学");
        assertThat(db.queryForObject("SELECT count(*) FROM diagnosis_reports WHERE account_id=?", Integer.class, owner)).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=? AND source_type='DIAGNOSIS' AND outcome='PASSED'", Integer.class, owner)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=? AND source_type='LEARNING' AND capability_id='sql' AND outcome='PASSED'", Integer.class, owner)).isOne();
    }

    private void job(String title, String requirements) {
        var id = UUID.randomUUID().toString();
        long job = db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('lever-weride',?) RETURNING id", Long.class,id);
        db.update("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,?,?,?)",job,title,requirements,"https://jobs.lever.co/weride/"+id);
    }

    private JsonNode reply(Map<String,?> input) {
        if (input.containsKey("requirements")) {
            var skills = ((List<?>)input.get("requirements")).stream().map(item -> Map.of(
                    "id", ((Map<?,?>)item).get("id"), "level", "MISSING", "quote", "", "technology", "", "foundation", "")).toList();
            return json.valueToTree(Map.of("skills",skills,"topics",List.of()));
        }
        if (input.containsKey("previousQuestions"))
            return json.valueToTree(Map.of("question","请写 SQL 统计 students 表行数。"));
        if (input.containsKey("answer")) {
            boolean correct = "SELECT COUNT(*) FROM students".equals(input.get("answer"));
            return json.valueToTree(Map.of("outcome",correct ? "PASSED" : "NEEDS_PRACTICE","feedback","核对 COUNT(*) 与表名。"));
        }
        if (input.containsKey("job")) {
            var skills = Arrays.asList(input.get("job").toString().split("；"));
            var evidence = json.valueToTree(input.get("evidence"));
            var findings = skills.stream().map(skill -> {
                var ids = evidence.valueStream().filter(e -> skill.equals("SQL") && e.path("capabilityId").asString().equals("sql")
                        && e.path("outcome").asString().equals("PASSED")).map(e -> e.path("id").asLong()).toList();
                return Map.of("requirement",skill,"status",ids.isEmpty() ? "PENDING" : "SUPPORTED","evidenceIds",ids,"resumeQuote","");
            }).toList();
            return json.valueToTree(Map.of("clauses",skills.stream().map(s -> Map.of("text",s,"kind","TECHNICAL")).toList(),
                    "percent",0,"findings",findings));
        }
        throw new AssertionError("Unexpected synthetic model input keys: " + input.keySet());
    }
}
