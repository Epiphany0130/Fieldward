package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import jakarta.servlet.Filter;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

class StudentInterviewTest extends PostgresIntegrationTest {
    static final String BASE="/api/realtime/student-interviews";
    @Autowired WebApplicationContext context;
    @Autowired Filter springSecurityFilterChain;
    @Autowired PasswordEncoder passwords;
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    @Autowired StudentInterviews interviews;
    @MockitoBean MentorModel model;
    MockMvc mvc;
    MockHttpSession login;
    long owner;
    @BeforeEach void student() throws Exception {
        mvc=MockMvcBuilders.webAppContextSetup(context).addFilters(springSecurityFilterChain).build();
        String email=UUID.randomUUID()+"@test.invalid";
        owner=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'Student',?,'STUDENT') RETURNING id",Long.class,email,passwords.encode("test-password"));
        db.update("INSERT INTO resume_versions(account_id,version,content) VALUES (?,1,'{\"skills\":[{\"name\":\"批量导入与对账\"}]}')",owner);
        db.update("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1)",owner);
        login=new MockHttpSession();
        var response=postJson("/api/auth/login",Map.of("email",email,"password","test-password"));
        assertThat(response.getResponse().getStatus()).isEqualTo(200);
        login=(MockHttpSession) response.getRequest().getSession(false);
        when(model.available()).thenReturn(true);
    }
    private org.springframework.test.web.servlet.MvcResult postJson(String path,Object data) throws Exception {
        var csrf=json.readTree(mvc.perform(get("/api/auth/csrf").session(login)).andReturn().getResponse().getContentAsString());
        return mvc.perform(post(path).session(login).header(csrf.get("headerName").asString(),csrf.get("token").asString())
            .contentType("application/json").content(json.writeValueAsString(data))).andReturn();
    }
    private JsonNode result(String path,Object data,int status) throws Exception {
        var response=postJson(path,data).getResponse();
        assertThat(response.getStatus()).as("%s %s",path,response.getContentAsString()).isEqualTo(status);
        return response.getContentAsByteArray().length==0 ? json.createObjectNode() : json.readTree(response.getContentAsByteArray());
    }
    private Map<String,Object> startInput() {
        return Map.of("consent",true,"accountId",Long.toString(owner),"requestId",UUID.randomUUID(),"resumeVersion",1,"directionId","java-backend","mode","PHONE");
    }
    private JsonNode turn(String id,int ordinal,String points,int status) throws Exception {
        return result(BASE+"/"+id+"/turn",Map.of("accountId",Long.toString(owner),"ordinal",ordinal,"points",points),status);
    }
    @Test void fullAttemptWindowDeclinesNewSessionsBeforeReservingCredit() throws Exception {
        db.update("""
                INSERT INTO ai_provider_calls(id,model,streaming,account_id,operation)
                SELECT gen_random_uuid(),'test',false,?,? FROM generate_series(1,?)
                """,owner,"STUDENT_INTERVIEW",5);
        result(BASE,startInput(),429);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=?",Integer.class,owner)).isZero();
    }

    @Test void trialWindowCountsUnknownAttemptsBeforeDispatch() throws Exception {
        String id=result(BASE,startInput(),200).path("id").asString();
        db.update("""
                INSERT INTO ai_provider_calls(id,model,streaming,account_id,operation)
                SELECT gen_random_uuid(),'test',false,?,? FROM generate_series(1,?)
                """,owner,"STUDENT_INTERVIEW",5);
        turn(id,0,"",429);
        verify(model,never()).completeJson(anyString(),any(),anyInt(),any(),any());
        assertThat(db.queryForObject("SELECT state FROM realtime_provider_gate WHERE session_id=?::uuid",String.class,id)).isEqualTo("NOT_STARTED");
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,owner)).isZero();
    }

    @Test void reportsOwnAnswersAndRecordsEvidenceOnceAcrossRepeatedRequests() throws Exception {
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenAnswer(call -> {
            JsonNode data=json.valueToTree((Object)call.getArgument(1));
            assertThat(data.toString()).contains("批量导入与对账","Java");
            return switch (data.path("ordinal").asInt()) {
                case 0 -> json.readTree("{\"question\":\"你怎样发现导入时的金额偏差？\"}");
                case 1 -> {
                    assertThat(data.toString()).contains("核对了导入总额");
                    yield json.readTree("{\"question\":\"总额一致时你如何检查漏行？\",\"feedback\":\"补充行级校验。\"}");
                }
                case 2 -> {
                    assertThat(data.toString()).contains("核对了导入总额","逐行比对交易号","总额一致时");
                    yield json.readTree("{\"summary\":\"能区分总额与行级校验。\",\"feedback\":\"可以补充重复交易号的处理。\",\"findings\":[{\"capabilityId\":\"sql\",\"outcome\":\"NEEDS_PRACTICE\",\"topicIndex\":1,\"quote\":\"逐行比对交易号\"}]}");
                }
                default -> throw new AssertionError(data);
            };
        });
        var input=startInput();
        String id=result(BASE,input,200).path("id").asString();
        assertThat(result(BASE,input,200).path("id").asString()).isEqualTo(id);
        assertThat(turn(id,0,"",200).path("question").asString()).contains("金额偏差");
        assertThat(turn(id,1,"核对了导入总额",200).path("question").asString()).contains("漏行");
        turn(id,1,"核对了导入总额",200);
        turn(id,1,"另一条回答",409);
        var finished=turn(id,2,"逐行比对交易号",200).path("report");
        assertThat(finished.path("topics").path(0).path("answerHighlights").asString()).isEqualTo("核对了导入总额");
        assertThat(finished.path("topics").path(1).path("feedback").asString()).contains("重复交易号");
        assertThat(turn(id,2,"逐行比对交易号",200).path("report")).isEqualTo(finished);
        assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=? AND source_type='INTERVIEW' AND outcome='NEEDS_PRACTICE'",Integer.class,owner)).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,owner)).isOne();
        verify(model,times(3)).completeJson(anyString(),any(),anyInt(),any(),any());
        student();
        turn(id,0,"",404);
    }
    @Test void providerFailureAfterOpeningPreservesReservationAndDoesNotReplayOrInventFeedback() throws Exception {
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenReturn(json.readTree("{\"question\":\"如何对账？\"}")).thenThrow(new IOException("timeout"));
        String id=result(BASE,startInput(),200).path("id").asString();
        turn(id,0,"",200);
        turn(id,1,"我按交易号分组",502);
        turn(id,1,"我按交易号分组",409);
        assertClosed(id,"SETTLED",1,2);
        assertThat(db.queryForObject("SELECT count(*) FROM interview_reports WHERE account_id=?",Integer.class,owner)).isZero();
        verify(model,times(2)).completeJson(anyString(),any(),anyInt(),any(),any());
    }
    private void assertClosed(String id,String expected,int charges,int attempts) throws Exception {
        for(int i=0;i<2;i++)
            assertThat(result(BASE+"/"+id+"/cancel",Map.of("accountId",Long.toString(owner)),200)
                    .path("reservation").asString()).isEqualTo(expected);
        assertThat(db.queryForObject("SELECT status FROM realtime_sessions WHERE id=?::uuid",String.class,id)).isEqualTo("COMPLETED");
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,owner)).isEqualTo(charges);
        assertThat(db.queryForObject("SELECT count(*) FROM ai_provider_calls WHERE reservation_id=? AND usage_status='UNKNOWN'",Integer.class,"realtime:"+id+":0")).isEqualTo(attempts);
    }
    @Test void endingAnUndeliveredOpeningReleasesCreditAndRetainsUnknownUsage() throws Exception {
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenThrow(new IOException("timeout"));
        String id=result(BASE,startInput(),200).path("id").asString();
        turn(id,0,"",502);
        assertClosed(id,"RELEASED",0,1);
    }
    @Test void expiredPausedReservationsResolveByDeliveryAndRecentFailuresRemainRetryable() throws Exception {
        when(model.completeJson(anyString(),any(),anyInt(),any(),any()))
                .thenThrow(new IOException("timeout")).thenReturn(json.readTree("{\"question\":\"如何验证？\"}")).thenThrow(new IOException("timeout"));
        for (boolean received:new boolean[]{false,true}) {
            String id=result(BASE,startInput(),200).path("id").asString();
            turn(id,0,"",received ? 200 : 502);
            if(received) turn(id,1,"检查重复交易",502);
            interviews.expireAbandoned();
            assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE request_id=?",String.class,"realtime:"+id+":0")).isEqualTo("ACTIVE");
            db.update("UPDATE realtime_sessions SET updated_at=now()-interval '25 hours' WHERE id=?::uuid",id);
            interviews.expireAbandoned();
            interviews.expireAbandoned();
            assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE request_id=?",String.class,"realtime:"+id+":0"))
                    .isEqualTo(received ? "SETTLED" : "RELEASED");
            assertClosed(id,received ? "SETTLED" : "RELEASED",received ? 1 : 0,received ? 2 : 1);
        }
    }
    @Test void cancellationBeforeDispatchReleasesReservationAndMissingConfigurationDoesNotReserve() throws Exception {
        String id=result(BASE,startInput(),200).path("id").asString();
        result(BASE+"/"+id+"/cancel",Map.of("accountId",Long.toString(owner)),200);
        assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE request_id=?",String.class,"realtime:"+id+":0")).isEqualTo("RELEASED");
        when(model.available()).thenReturn(false);
        result(BASE,startInput(),503);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=?",Integer.class,owner)).isOne();
    }

    @Test void usesTheChosenUploadedVersionAndPublishedJobWithContactsRedacted() throws Exception {
        UUID upload=UUID.randomUUID();
        db.update("""
                INSERT INTO resume_uploads(account_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes)
                VALUES (?,?,'练习.pdf','application/pdf',?,'主导对账服务切流 contact@example.invalid','document')
                """,owner,upload,"0".repeat(64));
        db.update("INSERT INTO resume_versions(account_id,version,upload_request_id,draft_revision) VALUES (?,2,?,NULL)",owner,upload);
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('lever-weride','source',true) ON CONFLICT(id) DO UPDATE SET authorized=true");
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('lever-weride',?) RETURNING id",Long.class,UUID.randomUUID().toString());
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'账务平台实习','能核验 SQL 汇总数据','https://jobs.lever.co/weride/test') RETURNING id",Long.class,job);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenAnswer(call -> {
            JsonNode data=json.valueToTree((Object)call.getArgument(1));
            assertThat(data.toString()).contains("主导对账服务切流","账务平台实习","能核验 SQL 汇总数据")
                .doesNotContain("contact@example.invalid","批量导入与对账","document");
            return json.readTree("{\"question\":\"在切流时如何核验汇总数据？\"}");
        });
        String id=result(BASE,Map.of("consent",true,"accountId",Long.toString(owner),"requestId",UUID.randomUUID(),"resumeVersion",2,"jobVersion",version,"mode","VIDEO"),200).path("id").asString();
        turn(id,0,"",200);
        assertThat(result(BASE+"/"+id+"/cancel",Map.of("accountId",Long.toString(owner)),200).path("reservation").asString()).isEqualTo("SETTLED");
        result(BASE+"/"+id+"/cancel",Map.of("accountId",Long.toString(owner)),200);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,owner)).isOne();
    }

    @Test void finalFeedbackFailureLeavesBothRealAnswersUnscoredAndBillingPending() throws Exception {
        when(model.completeJson(anyString(),any(),anyInt(),any(),any()))
            .thenReturn(json.readTree("{\"question\":\"如何聚合？\"}"),
                    json.readTree("{\"question\":\"如何验证？\",\"feedback\":\"解释了分组。\"}"),
                    json.readTree("{\"feedback\":\"回答提到比对。\",\"findings\":[]}"));
        String id=result(BASE,startInput(),200).path("id").asString();
        turn(id,0,"",200);
        turn(id,1,"按天分组",200);
        turn(id,2,"与源表比对",502);
        turn(id,2,"与源表比对",409);
        verify(model,times(3)).completeJson(anyString(),any(),anyInt(),any(),any());
        assertThat(db.queryForObject("SELECT count(*) FROM interview_reports WHERE account_id=?",Integer.class,owner)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=?",Integer.class,owner)).isZero();
        assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE request_id=?",String.class,"realtime:"+id+":0")).isEqualTo("ACTIVE");
    }

    @Test void ordinaryCallRequiresConsentAndLimitsEachConfirmedAnswer() throws Exception {
        var start=new java.util.HashMap<>(startInput());
        start.remove("consent");
        result(BASE,start,400);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=?",Integer.class,owner)).isZero();
        String id=result(BASE,startInput(),200).path("id").asString();
        turn(id,1,"字".repeat(321),400);
    }
    @Test void videoReportIncludesOnlyLocalPresentationAdviceAsSeparateFeedback() throws Exception {
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenAnswer(call -> {
            JsonNode data=json.valueToTree((Object)call.getArgument(1));
            assertThat(data.toString()).doesNotContain("避免背光");
            return switch(data.path("ordinal").asInt()) {
                case 0 -> json.readTree("{\"question\":\"请说明你的职责。\"}");
                case 1 -> json.readTree("{\"question\":\"如何检查？\",\"feedback\":\"职责明确。\"}");
                default -> json.readTree("{\"summary\":\"补充检查指标。\",\"feedback\":\"说明了复核。\",\"findings\":[]}");
            };
        });
        var start=new java.util.HashMap<>(startInput());
        start.put("mode","VIDEO");
        String id=result(BASE,start,200).path("id").asString();
        turn(id,0,"",200);
        turn(id,1,"我维护了对账脚本",200);
        var finished=result(BASE+"/"+id+"/turn",Map.of("accountId",Long.toString(owner),"ordinal",2,
                "points","我比对了每笔交易","presentation","建议避免背光，头肩入镜"),200);
        assertThat(finished.path("report").path("summary").asString()).contains("建议避免背光，头肩入镜");
        assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=?",Integer.class,owner)).isZero();
    }

    @Test void explicitlyRetryingAnUncertainTurnResumesTheSameReservationExactlyOnce() throws Exception {
        when(model.completeJson(anyString(),any(),anyInt(),any(),any()))
            .thenReturn(json.readTree("{\"question\":\"如何核对？\"}"))
            .thenThrow(new IOException("timeout"))
            .thenReturn(json.readTree("{\"question\":\"如何复核？\",\"feedback\":\"方法具体。\"}"))
            .thenReturn(json.readTree("{\"summary\":\"复核完整。\",\"feedback\":\"逻辑清楚。\",\"findings\":[]}"));
        String id=result(BASE,startInput(),200).path("id").asString();
        turn(id,0,"",200);
        turn(id,1,"按月聚合",502);
        result(BASE,startInput(),409);
        var active=json.readTree(mvc.perform(get(BASE+"/active").session(login).param("accountId",Long.toString(owner))).andReturn().getResponse().getContentAsByteArray());
        assertThat(active.path("retryable").asBoolean()).isTrue();
        var retry=Map.of("accountId",Long.toString(owner),"ordinal",1,"revision",active.path("revision").asInt());
        assertThat(result(BASE+"/"+id+"/retry",retry,200).path("question").asString()).contains("复核");
        assertThat(result(BASE+"/"+id+"/retry",retry,200).path("question").asString()).contains("复核");
        turn(id,2,"对照原表",200);
        verify(model,times(4)).completeJson(anyString(),any(),anyInt(),any(),any());
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=?",Integer.class,owner)).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,owner)).isOne();
    }
}
