package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;

/** Ordinary login, actual DOCX upload and Java ledger. The only model endpoint is a local HTTP stub. */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "server.servlet.session.cookie.secure=false","fieldward.jobs.sync-initial-delay-ms=86400000"})
class StudentDiagnosisBrowserIT extends PostgresIntegrationTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpServer PROVIDER = provider();
    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired PasswordEncoder passwords;
    @TempDir Path temp;

    @DynamicPropertySource static void localModel(DynamicPropertyRegistry properties) {
        properties.add("fieldward.mentor.endpoint",() -> "http://127.0.0.1:"+PROVIDER.getAddress().getPort()+"/chat");
        properties.add("fieldward.mentor.api-key",() -> "test-only-local");
    }
    @AfterAll static void stop() { PROVIDER.stop(0); }

    private static HttpServer provider() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            server.createContext("/chat", exchange -> {
                try (exchange) {
                    var messages = JSON.readTree(exchange.getRequestBody()).path("messages");
                    var input = JSON.readTree(messages.get(messages.size()-1).path("content").asString());
                    Object reply;
                    if (input.has("requirements")) {
                        reply = Map.of("skills",input.path("requirements").valueStream().map(skill -> Map.of(
                                "id",skill.path("id").asString(),"level","MISSING","quote","")).toList(),"topics",List.of());
                    } else if (!input.has("points") && input.path("resume").asString("").contains("Nebula Library")) {
                        reply=Map.of("modules",List.of("sql"),"capabilityId","sql","question","请介绍 Nebula Library 的查询方案。");
                    } else if (input.path("points").asString("").contains("组合索引")) {
                        reply=Map.of("outcome","PENDING","quote","组合索引","basis","需要具体的验证结果。","complete",false,
                                "capabilityId","sql","question","你怎样确认查询使用了组合索引？");
                    } else if (input.path("points").asString("").contains("执行计划")) {
                        reply=Map.of("outcome","NEEDS_PRACTICE","quote","执行计划","basis","需要练习阅读执行计划。","complete",true);
                    } else { exchange.sendResponseHeaders(422,-1); return; }
                    var body = JSON.writeValueAsBytes(Map.of("choices",List.of(Map.of("finish_reason","stop","message",
                            Map.of("role","assistant","content",JSON.writeValueAsString(reply)))),
                            "usage",Map.of("prompt_tokens",4,"completion_tokens",3,"total_tokens",7)));
                    exchange.getResponseHeaders().add("Content-Type","application/json");
                    exchange.sendResponseHeaders(200,body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
            return server;
        } catch (IOException e) { throw new IllegalStateException(e); }
    }

    @Test void signedInDesktopStudentUploadsOwnResumeResumesAndReadsFormalReport() throws Exception {
        var email = UUID.randomUUID()+"@test.invalid";
        var password = UUID.randomUUID().toString();
        long owner = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'学生',?,'STUDENT') RETURNING id",Long.class,email,passwords.encode(password));
        Path file = temp.resolve("portfolio.docx");
        try (var doc = new XWPFDocument(); var out = Files.newOutputStream(file)) {
            doc.createParagraph().createRun().setText("Nebula Library: 在课程项目中为借阅查询设计索引。");
            doc.write(out);
        }
        Path root = Path.of("src").toRealPath().getParent().getParent();
        var command = new ProcessBuilder("node",root.resolve("realtime-service/browser-test/student-diagnosis.mjs").toString(),
                root.resolve("web").toString(),Integer.toString(port),file.toString());
        command.environment().keySet().removeIf(name -> name.startsWith("VITE_FIELDWARD_") || name.equals("MIMO_API_KEY"));
        command.environment().put("FIELDWARD_TEST_EMAIL",email);
        command.environment().put("FIELDWARD_TEST_PASSWORD",password);
        var log = temp.resolve("browser.log");
        var child = command.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertThat(child.waitFor(110,TimeUnit.SECONDS)).as("Browser timeout").isTrue();
            assertThat(child.exitValue()).as("Browser journey: %s",Files.readString(log)).isZero();
        } finally {
            if (child.isAlive()) { child.descendants().forEach(ProcessHandle::destroyForcibly); child.destroyForcibly(); }
        }
        assertThat(db.queryForObject("SELECT extracted_text FROM resume_uploads WHERE account_id=?",String.class,owner)).contains("Nebula Library");
        JsonNode report = JSON.readTree(db.queryForObject("SELECT report::text FROM diagnosis_reports WHERE account_id=?",String.class,owner));
        assertThat(report.at("/findings/0/highlight").asString()).contains("执行计划");
        assertThat(db.queryForObject("SELECT count(*) FROM ai_provider_calls WHERE account_id=? AND operation='DESKTOP_DIAGNOSIS' AND usage_status='KNOWN'",Integer.class,owner)).isEqualTo(3);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND stage='DIAGNOSIS' AND status='SETTLED' AND request_id LIKE 'realtime:%'",Integer.class,owner)).isEqualTo(1);
    }
}
