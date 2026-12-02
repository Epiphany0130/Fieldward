package com.fieldward.realtime;

import com.fieldward.PostgresIntegrationTest;
import com.fieldward.account.AccountPrincipal;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@ActiveProfiles("local-interview")
@SpringBootTest(properties={"fieldward.realtime.interview-fixtures=true","server.address=127.0.0.1","fieldward.realtime.secret=local-interview-tests-only-32-char-secret",
    "fieldward.jobs.lever-china-enabled=false", "fieldward.admin.email=", "fieldward.admin.password=", "fieldward.mentor.api-key="})
class LocalInterviewSessionTest extends PostgresIntegrationTest {
    static final String SECRET="local-interview-tests-only-32-char-secret";
    @Autowired JdbcTemplate db;
    @Autowired LocalInterviewController controller;
    @Autowired RealtimeSessionService sessions;
    @Autowired RealtimeAuthorization auth;
    @Autowired tools.jackson.databind.json.JsonMapper json;

    private long student() {
        long owner=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'fixture','x','STUDENT') RETURNING id",Long.class,UUID.randomUUID()+"@test.invalid");
        db.update("INSERT INTO resume_versions(account_id,version,content) VALUES (?,1,'{\"skills\":[{\"name\":\"SQL\"}]}')",owner);
        db.update("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1)",owner);
        return owner;
    }
    private AccountPrincipal principal(long owner) {
        var principal=mock(AccountPrincipal.class);
        when(principal.accountId()).thenReturn(owner);
        return principal;
    }
    private LocalInterviewController.Open start(long owner) {
        return controller.start(principal(owner),new LocalInterviewController.Start(Long.toString(owner), UUID.randomUUID(),1L,null,"java-backend","PHONE"));
    }

    @Test void onlyAdmittedConnectionCanAdvanceAndCompleteBothTurns() {
        long owner=student();
        var open=start(owner);
        var event=new LocalInterviewController.Session(owner,open.id());
        var first=new LocalInterviewController.Turn(owner,open.id(),1,80000);
        assertThatThrownBy(() -> controller.turn(SECRET,open.grant(),first)).isInstanceOf(ResponseStatusException.class);
        assertThat(controller.admit(SECRET,open.grant(),event).question()).contains("Java","1");
        assertThatThrownBy(() -> controller.admit(SECRET,open.grant(),event)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> controller.turn(SECRET,auth.issue(owner,open.id()),first)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> controller.complete(SECRET,open.grant(),event)).isInstanceOf(ResponseStatusException.class);
        var followUp=controller.turn(SECRET,open.grant(),first);
        assertThat(followUp.question()).contains("检查结果");
        controller.turn(SECRET,open.grant(),new LocalInterviewController.Turn(owner,open.id(),2,50000));
        var report=controller.complete(SECRET,open.grant(),event);
        assertThat(report.topics().get(1).question()).isEqualTo(followUp.question());
        assertThat(report.summary()).contains("肩部构图未评估");
        assertThat(controller.complete(SECRET,open.grant(),event)).isEqualTo(report);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,owner)).isOne();
    }

    @Test void fixtureDirectionRequiresAnApprovedResumeAndLinksEachSavedTopicToItsAnswer() {
        long owner=student();
        var call=start(owner);
        var event=new LocalInterviewController.Session(owner,call.id());
        assertThatThrownBy(() -> controller.fixtureAdmit(SECRET,call.grant(),event)).isInstanceOf(ResponseStatusException.class);
        db.update("""
            UPDATE resume_versions SET content='{"experiences":[{"type":"PROJECT","context":"虚构练习：用 Spring Boot 实现订单查询与创建接口，练习参数校验和数据库索引。"}],"other":"private"}'
            WHERE account_id=? AND version=1
            """, owner);
        assertThat(controller.fixtureAdmit(SECRET,call.grant(),event)).isEqualTo(new LocalInterviewController.FixtureContext("order-service","java-backend"));
        assertThat(controller.fixturePermit(SECRET,call.grant(),event)).containsEntry("started",true);
        assertThatThrownBy(() -> controller.turn(SECRET,call.grant(),new LocalInterviewController.Turn(owner,call.id(),1,1000)))
            .isInstanceOf(ResponseStatusException.class);
        for (int ordinal : new int[]{1,2}) controller.fixtureTurn(SECRET,call.grant(),new LocalInterviewController.FixtureTurn(owner,call.id(),ordinal));
        assertThatThrownBy(() -> controller.complete(SECRET,call.grant(),event)).isInstanceOf(ResponseStatusException.class);
        var topics=java.util.List.of(new com.fieldward.mentor.InterviewReports.Topic("怎么排查？","联合索引","验证查询计划"),
                                     new com.fieldward.mentor.InterviewReports.Topic("如何处理空值？","非空校验","检查边界用例"));
        var finish=new LocalInterviewController.Session(owner,call.id(),null,null,null,topics);
        var report=controller.complete(SECRET,call.grant(),finish);
        assertThat(report.topics()).isEqualTo(topics);
        assertThat(report.summary()).contains("2 题已关联回答要点");
        assertThat(controller.complete(SECRET,call.grant(),finish)).isEqualTo(report);
        assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=?",Integer.class,owner)).isZero();
    }

    @Test void offlineSessionRejectsInjectedSemanticTopics() {
        long owner=student();
        var call=start(owner);
        var event=new LocalInterviewController.Session(owner,call.id());
        controller.admit(SECRET,call.grant(),event);
        controller.turn(SECRET,call.grant(),new LocalInterviewController.Turn(owner,call.id(),1,1000));
        controller.turn(SECRET,call.grant(),new LocalInterviewController.Turn(owner,call.id(),2,1000));
        var mixed=json.convertValue(java.util.Map.of("accountId",owner,"sessionId",call.id(),"topics",java.util.List.of()),
                LocalInterviewController.Session.class);
        assertThatThrownBy(() -> controller.complete(SECRET,call.grant(),mixed)).isInstanceOf(ResponseStatusException.class);
    }

    @Test void videoAdviceUsesOnlyTheBoundLightingCategoryAndSuppliesNoSkillEvidence() {
        long owner=student();
        var call=controller.start(principal(owner),new LocalInterviewController.Start(Long.toString(owner),UUID.randomUUID(),1L,null,"java-backend","VIDEO"));
        var session=new LocalInterviewController.Session(owner,call.id());
        assertThatThrownBy(() -> controller.admit(SECRET,call.grant(),session)).isInstanceOf(ResponseStatusException.class);
        var video=json.convertValue(java.util.Map.of("accountId",owner,"sessionId",call.id(),"mode","VIDEO","lighting","BACKLIT","framing","EDGE"),LocalInterviewController.Session.class);
        controller.admit(SECRET,call.grant(),video);
        controller.turn(SECRET,call.grant(),new LocalInterviewController.Turn(owner,call.id(),1,6000));
        controller.turn(SECRET,call.grant(),new LocalInterviewController.Turn(owner,call.id(),2,5000));
        assertThatThrownBy(() -> controller.complete(SECRET,call.grant(),session)).isInstanceOf(ResponseStatusException.class);
        var other=json.convertValue(java.util.Map.of("accountId",owner,"sessionId",call.id(),"mode","VIDEO","lighting","BRIGHT","framing","TILTED"),LocalInterviewController.Session.class);
        var report=controller.complete(SECRET,call.grant(),other);
        assertThat(report.summary()).contains("视频","画面建议","中央","补光","画面边缘").doesNotContain("明显倾斜","整体偏亮");
        assertThat(db.queryForObject("SELECT report->>'summary' FROM interview_reports WHERE session_id=?",String.class,call.id())).isEqualTo(report.summary());
        assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=? AND source_type='INTERVIEW'",Integer.class,owner)).isZero();
    }

    @Test void videoAdmittedBeforeBoundSamplesCanStillFinishWithUnassessedAdvice() {
        long owner=student();
        var call=controller.start(principal(owner),new LocalInterviewController.Start(Long.toString(owner),UUID.randomUUID(),1L,null,"java-backend","VIDEO"));
        var video=json.convertValue(java.util.Map.of("accountId",owner,"sessionId",call.id(),"mode","VIDEO","lighting","BRIGHT"),LocalInterviewController.Session.class);
        controller.admit(SECRET,call.grant(),video);
        db.update("UPDATE realtime_sessions SET local_video_framing=NULL,local_interview_lighting=NULL WHERE id=?",call.id());
        controller.turn(SECRET,call.grant(),new LocalInterviewController.Turn(owner,call.id(),1,6000));
        controller.turn(SECRET,call.grant(),new LocalInterviewController.Turn(owner,call.id(),2,5000));
        var report=controller.complete(SECRET,call.grant(),video);
        assertThat(report.summary()).contains("照明未评估","肩部构图未评估").doesNotContain("整体偏亮");
        assertThat(controller.complete(SECRET,call.grant(),video)).isEqualTo(report);
    }

    @Test void abandonedReservationReleasesOnceAndNewSessionCanStart() {
        long owner=student();
        var abandoned=start(owner);
        assertThatThrownBy(() -> start(owner)).isInstanceOf(ResponseStatusException.class);
        db.update("UPDATE realtime_sessions SET created_at=now()-interval '7 minutes' WHERE id=?",abandoned.id());
        controller.releaseAbandoned();
        controller.releaseAbandoned();
        assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE request_id=?",String.class,"realtime:"+abandoned.id()+":0")).isEqualTo("RELEASED");
        var next=start(owner);
        controller.cancel(principal(owner),next.id(),new LocalInterviewController.Owner(Long.toString(owner)));
        assertThat(sessions.get(owner,next.id()).status()).isEqualTo("PAUSED");
    }

    @Test void legacyAndDiagnosisSessionsCannotEnterLocalInterview() {
        long owner=student();
        for (String purpose : new String[]{"INTERVIEW","DIAGNOSIS"}) {
            var session=sessions.start(owner,purpose,"PHONE",UUID.randomUUID().toString());
            if ("DIAGNOSIS".equals(purpose)) db.update("UPDATE realtime_sessions SET local_synthetic=true WHERE id=?",session.id());
            assertThatThrownBy(() -> controller.admit(SECRET,auth.issue(owner,session.id()),new LocalInterviewController.Session(owner,session.id())))
                .isInstanceOfSatisfying(ResponseStatusException.class,e -> assertThat(e.getStatusCode().value()).isEqualTo(404));
        }
    }
}
