package com.fieldward.realtime;

import com.fieldward.PostgresIntegrationTest;
import com.fieldward.mentor.DiagnosisAtomicCompletion;
import com.fieldward.mentor.DiagnosisReports;
import com.fieldward.mentor.InterviewReports;
import com.fieldward.mentor.InterviewSessions;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.assertj.core.api.Assertions.*;

/** Real Python JavaApi over loopback HTTP into real Java services and isolated PostgreSQL.
 * MVC is standalone; this does not validate the security filter chain or production enablement. */
class PythonJavaHttpIntegrationTest extends PostgresIntegrationTest {
    private static final String SECRET = "01234567890123456789012345678901";
    @Autowired JdbcTemplate db;
    @Autowired DiagnosisIntent intents;
    @Autowired RealtimeSessionService sessions;
    @Autowired DiagnosisReports reports;
    @Autowired InterviewReports interviews;
    @Autowired InterviewSessions interviewSessions;
    @Autowired DiagnosisAtomicCompletion completion;
    @Autowired RealtimeGrantRenewal renewal;

    static void waitForProbe(Process child, long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
        try {
            if (!child.waitFor(timeout, unit)) throw new AssertionError("Synthetic Python probe timed out");
            if (child.exitValue() != 0) throw new AssertionError("Synthetic Python probe failed (output suppressed)");
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor();
            }
        }
    }

    @Test void timedOutSubprocessIsTerminatedAndReaped() throws Exception {
        var child = new ProcessBuilder("python3", "-c", "import time; time.sleep(30)").start();
        assertThatThrownBy(() -> waitForProbe(child, 100, java.util.concurrent.TimeUnit.MILLISECONDS))
                .isInstanceOf(AssertionError.class);
        assertThat(child.isAlive()).isFalse();
    }

    @Test void pythonClientCompletesRealJavaDiagnosisAndChargesOnce() throws Exception {
        runDiagnosisProbe("java_http_probe.py");
    }

    @Test void pcmWebSocketTurnCompletesRealJavaDiagnosis() throws Exception {
        runDiagnosisProbe("java_pcm_http_probe.py");
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "fieldward.browser-pcm", matches = "true")
    void browserCaptureCompletesRealJavaDiagnosis() throws Exception {
        runDiagnosisProbe("browser_pcm_http_probe.py");
    }

    private void runDiagnosisProbe(String probe) throws Exception {
        long owner = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?, 'Synthetic','hash','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid");
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')",owner);
        long assessment=db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt) VALUES (?,1,'java-backend',?,'WAITING_TEXT',1) RETURNING id",Long.class,owner,"a".repeat(64));
        db.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?)",owner,assessment);
        var session=intents.start(owner,intents.issue(owner),"java-backend","PHONE");
        var auth=new RealtimeAuthorization(SECRET, Clock.systemUTC());
        var mvc=MockMvcBuilders.standaloneSetup(new RealtimeInternalController(sessions,auth,interviews,reports,renewal,interviewSessions,completion,true)).build();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/api/internal/realtime", exchange -> {
            try {
                var req=request(HttpMethod.valueOf(exchange.getRequestMethod()), exchange.getRequestURI())
                        .contentType("application/json").content(exchange.getRequestBody().readAllBytes());
                for (String header : new String[]{"X-Realtime-Service","X-Realtime-Grant"}) {
                    String value=exchange.getRequestHeaders().getFirst(header); if(value!=null) req.header(header,value);
                }
                var response=mvc.perform(req).andReturn().getResponse();
                byte[] result=response.getContentAsByteArray(); exchange.getResponseHeaders().set("Content-Type","application/json");
                exchange.sendResponseHeaders(response.getStatus(),result.length); exchange.getResponseBody().write(result);
            } catch(Exception e) { byte[] result=e.toString().getBytes(StandardCharsets.UTF_8); exchange.sendResponseHeaders(500,result.length); exchange.getResponseBody().write(result); }
            finally {exchange.close();}
        });
        server.start();
        try {
            var script=Path.of("..","realtime-service","tests",probe).toAbsolutePath();
            var output = java.nio.file.Files.createTempFile("fieldward-synthetic-probe-", ".log");
            try {
                var process=new ProcessBuilder("python3",script.toString(),"http://127.0.0.1:"+server.getAddress().getPort(),Long.toString(owner),session.id().toString(),auth.issue(owner,session.id()))
                        .redirectErrorStream(true).redirectOutput(output.toFile()).start();
                waitForProbe(process, 30, java.util.concurrent.TimeUnit.SECONDS);
            } finally {java.nio.file.Files.deleteIfExists(output);}
            assertThat(db.queryForObject("SELECT status FROM realtime_sessions WHERE id=?",String.class,session.id())).isEqualTo("COMPLETED");
            assertThat(db.queryForObject("SELECT count(*) FROM diagnosis_reports WHERE session_id=?",Integer.class,session.id())).isEqualTo(1);
            assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",
                    Integer.class, owner)).isEqualTo(1);
            assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE request_id=?",String.class,"realtime:"+session.id()+":0")).isEqualTo("SETTLED");
        } finally {server.stop(0);}
    }
}
