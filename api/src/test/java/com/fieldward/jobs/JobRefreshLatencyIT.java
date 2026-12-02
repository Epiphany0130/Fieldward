package com.fieldward.jobs;

import com.fieldward.PostgresIntegrationTest;
import com.fieldward.mentor.MentorModel;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Explicit acceptance probe: run alone with -Dtest=JobRefreshLatencyIT. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "server.servlet.session.cookie.secure=false",
        "fieldward.admin.email=", "fieldward.admin.password=", "fieldward.mentor.api-key=",
        "fieldward.jobs.lever-china-enabled=false", "fieldward.jobs.lever-wing-enabled=false",
        "fieldward.jobs.sync-initial-delay-ms=600000", "fieldward.jobs.match-enabled=true",
        "fieldward.jobs.match-initial-delay-ms=5000", "fieldward.jobs.personal-analysis-initial-delay-ms=5000",
        "fieldward.jobs.match-interval-ms=5000", "fieldward.jobs.personal-analysis-interval-ms=5000"})
class JobRefreshLatencyIT extends PostgresIntegrationTest {
    private static final String SOURCE = "latency-fixture";
    private static final String EMAIL = "fixture@example.invalid";
    private static final String PASSWORD = "synthetic-test-only";
    private static final String PYTHON = "python-ai:python";
    @Autowired JdbcTemplate db;
    @Autowired JobMapper jobs;
    @Autowired JsonMapper json;
    @Autowired PasswordEncoder passwords;
    @Autowired TransactionTemplate tx;
    @MockitoBean MentorModel model;
    @LocalServerPort int port;
    final HttpClient client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();

    @TestConfiguration
    static class SourceConfiguration {
        @Bean JobSource syntheticSource() {
            return new JobSource() {
                public String id() { return SOURCE; }
                public boolean authorized() { return true; }
                public Set<String> allowedHosts() { return Set.of("jobs.example.invalid"); }
                public SourceBatch fetchChanges(String cursor) { throw new UnsupportedOperationException(); }
            };
        }
    }

    @Test void sampleCommittedChangesThroughScheduledWorkersAndAuthenticatedList() throws Exception {
        when(model.available()).thenReturn(true);
        when(model.completeJson(anyString(), any(), anyInt(), any(), any())).thenAnswer(invocation -> {
            Map<?, ?> payload = invocation.getArgument(1);
            if (payload.containsKey("jobText")) {
                var requirements = Arrays.stream(payload.get("jobText").toString().split("；"))
                        .map(skill -> new JobMatchService.Requirement(capability(skill), skill, skill)).toList();
                return json.valueToTree(Map.of("requirements", requirements));
            }
            var clauses = Arrays.asList(payload.get("job").toString().split("；"));
            var findings = clauses.stream().map(skill -> {
                var evidence = ((List<?>) payload.get("evidence")).stream()
                        .map(PersonalJobAnalysisService.Evidence.class::cast)
                        .filter(item -> item.capabilityId().equals(capability(skill)) && item.outcome().equals("PASSED"))
                        .map(PersonalJobAnalysisService.Evidence::id).toList();
                return Map.of("requirement", skill, "status", evidence.isEmpty() ? "MISSING" : "SUPPORTED",
                        "evidenceIds", evidence, "resumeQuote", "");
            }).toList();
            return json.valueToTree(Map.of("clauses", clauses.stream().map(skill -> Map.of("text", skill, "kind", "TECHNICAL")).toList(),
                    "percent", 0, "findings", findings));
        });
        long owner = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'Fixture',?,'STUDENT') RETURNING id", Long.class, EMAIL, passwords.encode(PASSWORD));
        var session = UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,'fixture','DIAGNOSIS','PHONE','COMPLETED')", session, owner);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'fixture','{}','{}')", session, owner);
        evidence(owner, "sql", "PASSED", "initial-sql");
        evidence(owner, PYTHON, "NEEDS_PRACTICE", "initial-python");
        String browserRoot = System.getProperty("fieldward.job-browser-root");
        if (browserRoot != null) {
            tx.executeWithoutResult(status -> { save("A", "SQL"); save("B", "SQL；Python"); });
            JobRefreshBrowserProbe.measure(java.nio.file.Path.of(browserRoot), port, EMAIL, PASSWORD,
                    () -> tx.executeWithoutResult(status -> save("A", "Python")),
                    () -> tx.execute(status -> {
                        evidence(owner, "sql", "NEEDS_PRACTICE", "recheck-sql");
                        return evidence(owner, PYTHON, "PASSED", "recheck-python");
                    }));
            return;
        }
        var csrf = get("/api/auth/csrf");
        send(request("/api/auth/login").header(csrf.path("headerName").asString(), csrf.path("token").asString())
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("email", EMAIL, "password", PASSWORD)))).build());
        tx.executeWithoutResult(status -> { save("A", "SQL"); save("B", "SQL；Python"); });
        long baselineStart = System.nanoTime();
        var baseline = await("baseline-complete", baselineStart, list(), rows -> ordered(rows, "A", 100, "B", 50) && extracted(rows));
        long oldVersion = baseline.get(0).path("match").path("jobVersion").asLong();

        tx.executeWithoutResult(status -> save("A", "Python"));
        long jobStart = System.nanoTime();
        var updated = firstRead();
        Predicate<JsonNode> jobReady = rows -> {
            var changed = row(rows, "A");
            assertThat(changed.path("match").path("jobVersion").asLong()).isGreaterThan(oldVersion);
            boolean pending = changed.path("personalAnalysis").isNull();
            assertThat(ordered(rows, "B", 50, "A", pending ? null : 0)).isTrue();
            if (!pending) assertThat(changed.path("personalAnalysis").path("findings").get(0).path("requirement").asString()).isEqualTo("Python");
            return !pending;
        };
        System.out.printf("job-refresh-first-read job ready=%d/1%n", jobReady.test(updated) ? 1 : 0);
        report("job-old-score-hidden", jobStart);
        var sorted = await("job-score-sorted", jobStart, updated, jobReady);
        await("job-score-and-requirements", jobStart, sorted, rows -> jobReady.test(rows) && extracted(rows));

        long latest = tx.execute(status -> {
            evidence(owner, "sql", "NEEDS_PRACTICE", "recheck-sql");
            return evidence(owner, PYTHON, "PASSED", "recheck-python");
        });
        long evidenceStart = System.nanoTime();
        var evidenceRows = firstRead();
        Predicate<JsonNode> evidenceReady = rows -> {
            assertThat(rows.size()).isEqualTo(2);
            for (var id : List.of("A", "B")) {
                var entry = row(rows, id);
                assertThat(entry.path("match").path("evidenceVersion").asLong()).isEqualTo(latest);
                var analysis = entry.path("personalAnalysis");
                if (analysis.isNull()) continue;
                assertThat(matches(entry, id, id.equals("A") ? 100 : 50)).isTrue();
                // B scores 50 both times. Only the new Python evidence can justify the new result.
                var supported = new java.util.ArrayList<String>();
                for (var finding : analysis.path("findings")) {
                    if (finding.path("status").asString().equals("SUPPORTED")) {
                        assertThat(finding.path("evidenceIds").size()).isEqualTo(1);
                        assertThat(finding.path("evidenceIds").get(0).asLong()).isEqualTo(latest);
                        supported.add(finding.path("requirement").asString());
                    }
                }
                assertThat(supported).containsExactly("Python");
            }
            if (rows.get(0).path("personalAnalysis").isNull()) assertThat(rows.get(1).path("personalAnalysis").isNull()).isTrue();
            return ordered(rows, "A", 100, "B", 50);
        };
        evidenceReady.test(evidenceRows);
        long ready = evidenceRows.valueStream().filter(entry -> !entry.path("personalAnalysis").isNull()).count();
        System.out.printf("job-refresh-first-read evidence ready=%d/2%n", ready);
        report("evidence-old-scores-hidden", evidenceStart);
        await("evidence-scores-sorted", evidenceStart, evidenceRows, evidenceReady);
        assertThat(db.queryForObject("SELECT count(*) FROM job_versions", Integer.class)).isEqualTo(3);
        assertThat(db.queryForObject("SELECT count(*) FROM personal_job_analyses WHERE status='READY'", Integer.class)).isEqualTo(5);
        assertThat(db.queryForObject("SELECT count(*) FROM job_requirement_snapshots WHERE status='READY'", Integer.class)).isEqualTo(3);
    }

    private static String capability(String skill) { return skill.equals("SQL") ? "sql" : PYTHON; }
    private long evidence(long owner, String capability, String outcome, String id) {
        return db.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,?,'LEARNING',?,?) RETURNING id", Long.class, owner, capability, id, outcome);
    }
    private void save(String id, String skills) {
        jobs.save(SOURCE, new JobSource.SourceJob(id, "Fixture " + id, skills, "https://jobs.example.invalid/" + id));
    }
    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(5));
    }
    private JsonNode send(HttpRequest req) throws Exception {
        var response = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s %s", req.method(), req.uri().getPath()).isEqualTo(200);
        return json.readTree(response.body());
    }
    private JsonNode get(String path) throws Exception { return send(request(path).GET().build()); }
    private JsonNode list() throws Exception { return get("/api/jobs/matches"); }
    private static JsonNode row(JsonNode rows, String id) {
        for (var row : rows) if (row.path("job").path("sourceJobId").asString().equals(id)) return row;
        throw new AssertionError("Missing synthetic job " + id);
    }
    private static boolean extracted(JsonNode rows) {
        for (var row : rows) if (!row.path("match").path("status").asString().equals("ESTIMATE")) return false;
        return true;
    }
    private static boolean ordered(JsonNode rows, String first, Integer firstScore, String second, Integer secondScore) {
        return rows.size() == 2 && matches(rows.get(0), first, firstScore) && matches(rows.get(1), second, secondScore);
    }
    private static boolean matches(JsonNode row, String id, Integer score) {
        var percent = row.path("personalAnalysis").path("percent");
        return row.path("job").path("sourceJobId").asString().equals(id)
                && (score == null ? row.path("personalAnalysis").isNull() : percent.isIntegralNumber() && percent.asInt() == score);
    }
    private JsonNode firstRead() throws Exception {
        Thread.sleep(Long.getLong("fieldward.probe-first-read-delay-ms", 0L));
        return list();
    }
    private JsonNode await(String name, long start, JsonNode rows, Predicate<JsonNode> expected) throws Exception {
        do {
            if (expected.test(rows)) { report(name, start); return rows; }
            Thread.sleep(100);
            rows = list();
        } while (System.nanoTime() - start < Duration.ofSeconds(35).toNanos());
        throw new AssertionError(name + " timed out: " + rows);
    }
    private static void report(String name, long start) {
        System.out.printf("job-refresh %s %.3f ms%n", name, (System.nanoTime() - start) / 1e6);
    }
}
