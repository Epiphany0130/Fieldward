package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Application-level synthetic journey; does not exercise browser media or real providers. */
class BeginnerJourneyIntegrationTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired CareerPlans plans;
    @Autowired LearningService learning;
    @Autowired MentorTurns turns;
    @Autowired DiagnosisSessions diagnosis;
    @Autowired DiagnosisReports reports;
    @Autowired CapabilityService capabilities;
    @Autowired com.fieldward.realtime.RealtimeSessionService realtime;
    @Autowired org.springframework.context.ApplicationContext application;
    @Autowired JsonMapper json;
    @MockitoBean MentorModel model;

    @Test void beginnerCanExploreLearnChooseDirectionAndReceiveDiagnosisAndRoute() throws Exception {
        long owner=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'初学者','x','STUDENT') RETURNING id",Long.class,UUID.randomUUID()+"@test.invalid");
        String resume="{\"profile\":{\"name\":\"测试\"},\"education\":{\"school\":\"测试大学\"},\"experiences\":[],\"skills\":[]}";
        db.update("INSERT INTO resume_drafts(account_id,content,revision) VALUES (?,CAST(? AS jsonb),1)",owner,resume);
        var submissions=Class.forName("com.fieldward.resume.ResumeSubmissions");
        var submit=submissions.getDeclaredMethod("submitDraft",long.class,long.class); submit.setAccessible(true);
        submit.invoke(application.getBean(submissions),owner,1L);
        var exploration=plans.beginExploration(owner);
        assertThat(exploration.conversationId()).isNotBlank();
        assertThat(turns.history(owner,null,null,null,true).turns().getFirst().mentorReply()).contains("？");
        var topic=learning.openTopic(owner,"sql");
        assertThat(turns.history(owner,Long.valueOf(topic.id()),null,null,true).turns().getFirst().mentorReply()).contains("SQL");
        assertThat(reports.hasCompleted(owner)).isFalse();
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('lever-weride','企业官网',true) ON CONFLICT(id) DO UPDATE SET authorized=true");
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('lever-weride',?) RETURNING id",Long.class,UUID.randomUUID().toString());
        db.update("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'Java 实习','熟悉 SQL','https://jobs.lever.co/weride/example')",job);
        var beforeJob=jobFor(owner,job);
        assertThat(beforeJob.path("match").path("status").asString()).isEqualTo("DIAGNOSIS_REQUIRED");
        assertThat(beforeJob.path("personalAnalysis").isNull()).isTrue();

        when(model.available()).thenReturn(true);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenAnswer(invocation -> {
            var input=(java.util.Map<?,?>)invocation.getArgument(1);
            var requirements=(List<?>)input.get("requirements");
            var skills=requirements.stream().map(v -> java.util.Map.of("id",((java.util.Map<?,?>)v).get("id"),"level","MISSING","quote","","technology","","foundation","")).toList();
            return json.valueToTree(java.util.Map.of("skills",skills,"topics",List.of()));
        });
        plans.start(owner,1,"java-backend");
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        CareerPlans.Summary current;
        do {
            current=plans.current(owner);
            if (current!=null && current.status()!=CareerMapper.Status.ANALYZING) break;
            Thread.sleep(25);
        } while (System.nanoTime()<deadline);
        assertThat(current.status()).isEqualTo(CareerMapper.Status.READY);
        assertThat(current.directionId()).isEqualTo("java-backend");
        assertThat(current.report().skills()).allSatisfy(skill -> assertThat(skill.level()).isEqualTo(CareerFit.Level.MISSING));

        var session=diagnosis.start(owner,"java-backend","PHONE",UUID.randomUUID().toString());
        // A synthetic final outcome exercises persistence only; no realtime provider is claimed.
        realtime.finish(owner,session.id(),"finish-journey");
        var report=reports.complete(owner,session.id(),"report-journey",new DiagnosisReports.Input("java-backend","模拟诊断",List.of(new DiagnosisReports.Finding("sql","NEEDS_PRACTICE","回答缺少索引依据")),null));
        assertThat(report.pending()).isNotEmpty();
        var afterJob=jobFor(owner,job);
        assertThat(afterJob.path("match").path("status").asString()).isNotEqualTo("DIAGNOSIS_REQUIRED");
        assertThat(afterJob.path("personalAnalysis").isNull()).isTrue();
        assertThat(report.presentation()).isEqualTo("未评估");
        var route=capabilities.currentRoute(owner,"java-backend");
        assertThat(route.capabilities()).isNotEmpty();
        assertThat(route.capabilities().getFirst().capabilityId()).isEqualTo("sql");
        assertThat(route.capabilities().getFirst().currentOutcome()).isEqualTo("NEEDS_PRACTICE");
        assertThat(reports.complete(owner,session.id(),"report-journey",new DiagnosisReports.Input("java-backend","模拟诊断",List.of(new DiagnosisReports.Finding("sql","NEEDS_PRACTICE","回答缺少索引依据")),null))).isEqualTo(report);
    }
    private tools.jackson.databind.JsonNode jobFor(long owner,long job) throws Exception {
        var principal=mock(com.fieldward.account.AccountPrincipal.class);
        when(principal.accountId()).thenReturn(owner);
        var controller=Class.forName("com.fieldward.jobs.JobMatchController");
        var list=controller.getDeclaredMethod("list",com.fieldward.account.AccountPrincipal.class); list.setAccessible(true);
        var entries=json.valueToTree(list.invoke(application.getBean(controller),principal));
        for (var entry:entries) if (entry.path("job").path("id").asLong()==job) return entry;
        throw new AssertionError("synthetic job missing from market");
    }
}
