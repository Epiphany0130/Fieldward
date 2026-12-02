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

/** Explicit desktop acceptance using a loopback model, isolated SQL and two disposable students. */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "server.address=127.0.0.1","server.servlet.session.cookie.secure=false",
        "fieldward.jobs.sync-initial-delay-ms=86400000","fieldward.jobs.lever-china-enabled=true",
        "fieldward.mentor.api-key=loopback-fixture","fieldward.mentor.model=local-fixture",
        "fieldward.admin.email=","fieldward.admin.password="})
class StudentInterviewBrowserIT extends PostgresIntegrationTest {
    private static HttpServer provider;
    @DynamicPropertySource static void localProvider(DynamicPropertyRegistry properties) throws IOException {
        provider=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var json=JsonMapper.builder().build();
        provider.createContext("/chat",exchange -> {
            try (exchange) {
                var request=json.readTree(exchange.getRequestBody());
                var input=json.readTree(request.path("messages").path(1).path("content").asString());
                String data=input.toString();
                Map<String,?> result;
                if (input.path("ordinal").asInt()==0 && data.contains("对账切流") && data.contains("测试账务岗位"))
                    result=Map.of("question","切流项目中你如何核对交易？");
                else if (input.path("ordinal").asInt()==0 && data.contains("图书检索") && data.contains("Java"))
                    result=Map.of("question","图书检索如何设计查询？");
                else if (input.path("ordinal").asInt()==1 && data.contains("逐日核对总额"))
                    result=Map.of("feedback","按天核对能定位差异。","question","逐日总额相等时如何找出错行？");
                else if (input.path("ordinal").asInt()==2 && data.contains("逐日核对总额") && data.contains("按交易号连接明细"))
                    result=Map.of("feedback","可以加入重复交易号测试。","summary","通过明细解释了总额一致时的差错。",
                            "findings",List.of(Map.of("capabilityId","sql","outcome","PASSED","topicIndex",1,"quote","按交易号连接明细")));
                else {
                    exchange.sendResponseHeaders(422,-1); return;
                }
                var body=json.writeValueAsBytes(Map.of("choices",List.of(Map.of("message",Map.of("content",json.writeValueAsString(result)),"finish_reason","stop")),
                        "usage",Map.of("prompt_tokens",20,"completion_tokens",10,"total_tokens",30)));
                exchange.getResponseHeaders().set("Content-Type","application/json");
                exchange.sendResponseHeaders(200,body.length); exchange.getResponseBody().write(body);
            }
        });
        provider.start();
        properties.add("fieldward.mentor.endpoint",()->"http://127.0.0.1:"+provider.getAddress().getPort()+"/chat");
    }
    @AfterAll static void closeProvider() { if (provider!=null) provider.stop(0); }
    @Autowired JdbcTemplate db;
    @Autowired PasswordEncoder passwords;
    @LocalServerPort int port;
    @TempDir Path temp;

    private long student(String email,String password) {
        long owner=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'练习生',?,'STUDENT') RETURNING id",Long.class,email,passwords.encode(password));
        db.update("INSERT INTO resume_versions(account_id,version,content) VALUES (?,1,'{\"skills\":[{\"name\":\"图书检索\"}]}')",owner);
        db.update("INSERT INTO mentor_main_conversations(account_id,first_resume_version,career_onboarding_required) VALUES (?,1,false)",owner);
        return owner;
    }
    @Test void completesJobCallReviewsQuestionAndStartsNewDirectionWithoutSharingAccounts() throws Exception {
        String email=UUID.randomUUID()+"@test.invalid",other=UUID.randomUUID()+"@test.invalid",password=UUID.randomUUID().toString();
        long owner=student(email,password),otherOwner=student(other,password);
        UUID upload=UUID.randomUUID();
        db.update("""
                INSERT INTO resume_uploads(account_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes)
                VALUES (?,?,'测试简历.pdf','application/pdf',?,'负责对账切流','fixture-document')
                """,owner,upload,"0".repeat(64));
        db.update("INSERT INTO resume_versions(account_id,version,upload_request_id,draft_revision) VALUES (?,2,?,NULL)",owner,upload);
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('lever-weride','source',true) ON CONFLICT(id) DO UPDATE SET authorized=true");
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('lever-weride',?) RETURNING id",Long.class,UUID.randomUUID().toString());
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'测试账务岗位','能核验 SQL 汇总数据','https://jobs.lever.co/weride/test') RETURNING id",Long.class,job);
        Path root=Path.of(System.getProperty("fieldward.workspace","..")).toAbsolutePath().normalize();
        var process=new ProcessBuilder("node",root.resolve("realtime-service/browser-test/student-interview.mjs").toString(),root.resolve("web").toString(),String.valueOf(port));
        var env=process.environment();
        env.put("FIELDWARD_TEST_EMAIL",email); env.put("FIELDWARD_TEST_PASSWORD",password);
        env.put("FIELDWARD_OTHER_EMAIL",other); env.put("FIELDWARD_OTHER_PASSWORD",password);
        env.put("FIELDWARD_TEST_JOB",String.valueOf(version));
        Path output=temp.resolve("browser.log");
        var driver=process.redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertThat(driver.waitFor(115,TimeUnit.SECONDS)).as("Chrome timed out: %s",Files.readString(output)).isTrue();
            assertThat(driver.exitValue()).as("Chrome: %s",Files.readString(output)).isZero();
        } finally {
            if (driver.isAlive()) {
                var descendants=driver.descendants().toList();
                driver.destroyForcibly(); descendants.forEach(ProcessHandle::destroyForcibly); driver.waitFor();
            }
        }
        assertThat(db.queryForObject("SELECT count(*) FROM ai_provider_calls WHERE account_id=? AND operation='STUDENT_INTERVIEW' AND usage_status='KNOWN'",Integer.class,owner)).isEqualTo(4);
        assertThat(db.queryForObject("SELECT count(*) FROM interview_reports WHERE account_id=?",Integer.class,owner)).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=? AND capability_id='sql' AND outcome='PASSED'",Integer.class,owner)).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,owner)).isEqualTo(2);
        assertThat(db.queryForObject("SELECT count(*) FROM interview_reports WHERE account_id=?",Integer.class,otherOwner)).isZero();
    }
}
