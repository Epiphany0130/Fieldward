package com.fieldward.account;

import com.fieldward.PostgresIntegrationTest;
import com.fieldward.credits.CreditService;
import com.fieldward.mentor.MentorModel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

/** An opt-in UI acceptance test with two fresh browser profiles and one historical student account. */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
        "server.address=127.0.0.1","server.servlet.session.cookie.secure=false",
        "fieldward.admin.email=","fieldward.admin.password=","fieldward.jobs.sync-initial-delay-ms=86400000",
        "fieldward.jobs.lever-china-enabled=true","fieldward.jobs.lever-wing-enabled=false"})
class ReturningStudentBrowserIT extends PostgresIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired CreditService credits;
    @Autowired AdminRoutesController routes;
    @Autowired PasswordEncoder passwords;
    @MockitoBean MentorModel model;
    @LocalServerPort int port;
    @TempDir Path temp;

    @Test void exhaustedStudentReadsLegacyReportAndKeepsApplicationAndEvidenceAfterRouteUpdate() throws Exception {
        String token = UUID.randomUUID().toString();
        String email = token+"@test.invalid", password=UUID.randomUUID().toString(), direction="compat-"+token.substring(0,8);
        String jobTitle="查询练习实习 "+token.substring(0,8);
        long owner=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'历史学生',?,'STUDENT') RETURNING id",Long.class,email,passwords.encode(password));
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')",owner);
        db.update("INSERT INTO mentor_main_conversations(account_id,first_resume_version,career_onboarding_required) VALUES (?,1,false)",owner);
        routes.create(new AdminRoutesController.CreateInput(direction,"测试查询方向","测试描述","查询实习",List.of(new AdminRoutesController.Item("sql","原版查询课程","旧课程目标"))));
        db.update("UPDATE career_route_items SET legacy_skill_id='sql' WHERE direction_id=? AND version=1",direction);
        long assessment=db.queryForObject("""
                INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt,report)
                VALUES (?,1,?,?,'READY',1,'{"stage":"LEARNING","coreCovered":false,"interviewThreshold":60,"sourceQuality":"READABLE",
                  "skills":[{"skillId":"sql","title":"旧简历中的查询练习","weight":1,"core":false,"level":"MISSING"}],"roadmap":[]}')
                RETURNING id
                """,Long.class,owner,direction,"a".repeat(64));
        db.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?)",owner,assessment);
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('lever-weride','测试来源',true) ON CONFLICT(id) DO NOTHING");
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('lever-weride',?) RETURNING id",Long.class,token);
        db.update("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,?,'SQL',?)",job,jobTitle,"https://jobs.lever.co/weride/"+token);
        assertThat(credits.callAvailability(owner,"FREE").balance()).isPositive();
        for (String stage : List.of("DIAGNOSIS","SKILLS","INTERVIEW","LEARNING","VERIFICATION","JOB_ANALYSIS","FREE")) {
            long available=credits.callAvailability(owner,stage).available();
            if (available>0) {
                String request=token+"-"+stage;
                credits.reserve(owner,request,stage,available);
                credits.settle(request,available);
            }
        }
        assertThat(credits.callAvailability(owner,"FREE").balance()).isZero();
        int before=ledgerEntries(owner);
        when(model.available()).thenReturn(true);
        run("original",email,password,jobTitle);
        var original=evidence(owner);
        assertThat(original).hasSize(1);
        routes.update(direction,new AdminRoutesController.Input(1,"测试查询方向","测试描述","查询实习",List.of(new AdminRoutesController.Item("sql","新版查询课程","新课程目标"))));
        run("updated",email,password,jobTitle);
        assertThat(evidence(owner)).isEqualTo(original);
        assertThat(mockingDetails(model).getInvocations()).extracting(call -> call.getMethod().getName()).doesNotContain("stream");
        assertThat(ledgerEntries(owner)).isEqualTo(before);
        assertThat(credits.callAvailability(owner,"FREE").balance()).isZero();
    }
    private List<Long> evidence(long owner) {
        return db.queryForList("SELECT id FROM capability_evidence WHERE account_id=? AND capability_id='sql' AND source_type='LEGACY_ASSESSMENT' AND outcome='PENDING'",Long.class,owner);
    }
    private int ledgerEntries(long owner) {
        return db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=?",Integer.class,owner);
    }
    private void run(String phase,String email,String password,String jobTitle) throws Exception {
        Path root=Path.of("..").toAbsolutePath().normalize();
        var builder=new ProcessBuilder("node",root.resolve("realtime-service/browser-test/legacy-route-credits.mjs").toString(),root.resolve("web").toString(),Integer.toString(port),phase);
        builder.environment().put("FIELDWARD_TEST_EMAIL",email);
        builder.environment().put("FIELDWARD_TEST_PASSWORD",password);
        builder.environment().put("FIELDWARD_FIXTURE_JOB",jobTitle);
        Path log=temp.resolve(phase+".log");
        var child=builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertThat(child.waitFor(70,TimeUnit.SECONDS)).as("Chrome timed out in %s",phase).isTrue();
            assertThat(child.exitValue()).as("%s",Files.readString(log)).isZero();
        } finally {
            if(child.isAlive()) {
                var descendants=child.descendants().toList();
                child.destroyForcibly();
                descendants.forEach(ProcessHandle::destroyForcibly);
                child.waitFor();
            }
        }
    }
}
