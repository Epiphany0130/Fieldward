package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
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
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "server.address=127.0.0.1","server.servlet.session.cookie.secure=false","fieldward.jobs.lever-china-enabled=false",
        "fieldward.mentor.api-key=loopback-fixture","fieldward.mentor.model=local-fixture",
        "fieldward.admin.email=","fieldward.admin.password="})
class StudentTopicCallBrowserIT extends PostgresIntegrationTest {
    @Autowired LearningService learning;
    @Autowired JdbcTemplate db;
    @Autowired PasswordEncoder passwords;
    @LocalServerPort int port;
    @TempDir Path temp;
    static HttpServer local;
    static final String SECRET="demo-voice-points-fixture-only-abcdef";
    @DynamicPropertySource static void localProviders(DynamicPropertyRegistry properties) throws Exception {
        local=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var json=JsonMapper.builder().build();
        local.createContext("/points",exchange -> {
            try (exchange) {
                if (!SECRET.equals(exchange.getRequestHeaders().getFirst("X-Fieldward-Voice")) ||
                        exchange.getRequestBody().readAllBytes().length<8000) { exchange.sendResponseHeaders(400,-1); return; }
                byte[] reply=json.writeValueAsBytes(Map.of("points","语音草稿待核对"));
                exchange.sendResponseHeaders(200,reply.length); exchange.getResponseBody().write(reply);
            }
        });
        local.createContext("/chat",exchange -> {
            try (exchange) {
                var input=json.readTree(exchange.getRequestBody());
                String data=input.toString();
                if (!input.path("stream").asBoolean(false) || data.contains("语音草稿待核对") || !data.contains("按部门分组")) {
                    exchange.sendResponseHeaders(422,-1); return;
                }
                String text=data.contains("过滤空值") ? "请比较过滤前后的计数。" : "分组表达清楚。接下来如何处理空值？";
                String chunk=json.writeValueAsString(Map.of("choices",List.of(Map.of("delta",Map.of("content",text),"finish_reason","stop")),
                        "usage",Map.of("prompt_tokens",20,"completion_tokens",10,"total_tokens",30)));
                byte[] body=("data: "+chunk+"\n\ndata: [DONE]\n\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type","text/event-stream;charset=UTF-8");
                exchange.sendResponseHeaders(200,body.length); exchange.getResponseBody().write(body);
            }
        });
        local.start();
        properties.add("fieldward.mentor.endpoint",()->"http://127.0.0.1:"+local.getAddress().getPort()+"/chat");
        properties.add("fieldward.voice.port",()->local.getAddress().getPort());
        properties.add("fieldward.voice.secret",()->SECRET);
    }
    @AfterAll static void close() { if (local!=null) local.stop(0); }
    @Test void microphoneAndVideoTeachInOneExistingTopicAndBillOnlyConfirmedPoints() throws Exception {
        String email=UUID.randomUUID()+"@test.invalid",password=UUID.randomUUID().toString();
        long owner=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'练习生',?,'STUDENT') RETURNING id",Long.class,email,passwords.encode(password));
        db.update("INSERT INTO resume_versions(account_id,version,content) VALUES (?,1,'{}')",owner);
        long conversation=db.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version,career_onboarding_required) VALUES (?,1,false) RETURNING id",Long.class,owner);
        var side=learning.openTopic(owner,"sql");
        Path root=Path.of(System.getProperty("fieldward.workspace","..")).toAbsolutePath().normalize();
        var command=new ProcessBuilder("node",root.resolve("realtime-service/browser-test/student-topic-call.mjs").toString(),
                root.resolve("web").toString(),Integer.toString(port));
        command.environment().put("FIELDWARD_TEST_EMAIL",email); command.environment().put("FIELDWARD_TEST_PASSWORD",password);
        command.environment().put("FIELDWARD_TEST_SIDE",side.id());
        var output=temp.resolve("browser.log");
        var driver=command.redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertThat(driver.waitFor(115,TimeUnit.SECONDS)).as("Chrome timeout: %s",Files.readString(output)).isTrue();
            assertThat(driver.exitValue()).as("Chrome: %s",Files.readString(output)).isZero();
        } finally {
            if (driver.isAlive()) {
                var descendants=driver.descendants().toList(); driver.destroyForcibly();
                descendants.forEach(ProcessHandle::destroyForcibly); driver.waitFor();
            }
        }
        assertThat(db.queryForList("SELECT student_message FROM mentor_turns WHERE conversation_id=? AND side_chat_id=? AND student_message IS NOT NULL AND status='COMPLETED' ORDER BY id",
                String.class,conversation,Long.parseLong(side.id()))).containsExactly("按部门分组","过滤空值");
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND stage='LEARNING' AND status='SETTLED'",Integer.class,owner)).isEqualTo(2);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,owner)).isEqualTo(2);
        assertThat(db.queryForObject("SELECT count(*) FROM ai_provider_calls WHERE account_id=? AND usage_status='KNOWN'",Integer.class,owner)).isEqualTo(2);
        assertThat(db.queryForObject("SELECT count(*) FROM realtime_sessions WHERE account_id=?",Integer.class,owner)).isZero();
    }
}
