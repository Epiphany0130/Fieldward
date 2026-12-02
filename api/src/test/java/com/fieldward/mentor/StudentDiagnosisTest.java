package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import com.fieldward.account.AccountPrincipal;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class StudentDiagnosisTest extends PostgresIntegrationTest {
    @Autowired WebApplicationContext context;
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    @Autowired DiagnosisReports reports;
    @MockitoBean MentorModel model;
    MockMvc http;
    long owner;
    String base = "/api/mentor/desktop-diagnoses";

    @BeforeEach void setup() {
        http = MockMvcBuilders.webAppContextSetup(context).build();
        owner = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'Student','x','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid");
        var upload = UUID.randomUUID();
        db.update("""
                INSERT INTO resume_uploads(account_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes)
                VALUES (?,?,'portfolio.pdf','application/pdf',?,'星图实训：为 PostgreSQL 查询设计复合索引。联系 synth@example.invalid',?)
                """, owner, upload, "d".repeat(64), new byte[]{1});
        db.update("INSERT INTO resume_versions(account_id,version,upload_request_id) VALUES (?,1,?)",owner,upload);
        long target = db.queryForObject("""
                INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt)
                VALUES (?,1,'java-backend',?,'WAITING_TEXT',1) RETURNING id
                """,Long.class,owner,"b".repeat(64));
        db.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?)",owner,target);
        login(owner);
    }

    void login(long id) {
        var principal = mock(AccountPrincipal.class);
        when(principal.accountId()).thenReturn(id);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal,null,java.util.List.of()));
    }
    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    JsonNode send(String path, Object request, int expected) throws Exception {
        var result = http.perform(post(base+path).contentType("application/json").content(json.writeValueAsString(request))).andReturn().getResponse();
        assertThat(result.getStatus()).as("POST "+path).isEqualTo(expected);
        return result.getContentAsByteArray().length==0 ? json.nullNode() : json.readTree(result.getContentAsByteArray());
    }

    Map<String,Object> start(UUID request,String mode,boolean consent) {
        return Map.of("accountId",Long.toString(owner),"directionId","java-backend","mode",mode,"requestId",request,"consent",consent);
    }

    @Test void fullAttemptWindowDeclinesNewSessionsBeforeReservingCredit() throws Exception {
        db.update("""
                INSERT INTO ai_provider_calls(id,model,streaming,account_id,operation)
                SELECT gen_random_uuid(),'test',false,?,? FROM generate_series(1,?)
                """,owner,"DESKTOP_DIAGNOSIS",9);
        when(model.available()).thenReturn(true);
        send("",start(UUID.randomUUID(),"PHONE",true),429);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=?",Integer.class,owner)).isZero();
    }

    @Test void trialWindowCountsUnknownAttemptsBeforeDispatch() throws Exception {
        when(model.available()).thenReturn(true);
        String id=send("",start(UUID.randomUUID(),"PHONE",true),200).path("sessionId").asString();
        db.update("""
                INSERT INTO ai_provider_calls(id,model,streaming,account_id,operation)
                SELECT gen_random_uuid(),'test',false,?,? FROM generate_series(1,?)
                """,owner,"DESKTOP_DIAGNOSIS",9);
        send("/"+id+"/question",Map.of("accountId",Long.toString(owner)),429);
        verify(model,never()).completeJson(anyString(),any(),anyInt(),any(),any());
        assertThat(db.queryForObject("SELECT state FROM realtime_provider_gate WHERE session_id=?::uuid",String.class,id)).isEqualTo("NOT_STARTED");
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,owner)).isZero();
    }

    @Test void normalStudentCompletesOwnAdaptiveDiagnosisAndReplaysWithoutDuplicateCharges() throws Exception {
        when(model.available()).thenReturn(true);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenAnswer(call -> {
            var input = json.valueToTree(call.getArgument(1,Object.class));
            if (!input.has("points")) {
                assertThat(input.path("resume").asString()).contains("星图实训").doesNotContain("synth@example.invalid");
                assertThat(input.path("directionId").asString()).isEqualTo("java-backend");
                return json.readTree("""
                    {"modules":["sql"],"capabilityId":"sql","question":"为什么为星图查询选择复合索引？"}
                    """);
            }
            assertThat(input.path("points").asString()).contains("时间排序");
            assertThat(input.path("question").asString()).contains("星图");
            return json.readTree("""
                    {"outcome":"NEEDS_PRACTICE","quote":"时间排序","basis":"需要说明复合索引的字段顺序。",
                     "complete":false,"capabilityId":"sql","question":"怎样验证按时间排序的查询使用了索引？"}
                    """);
        });
        UUID request = UUID.randomUUID();
        String session = send("",start(request,"PHONE",true),200).path("sessionId").asString();
        assertThat(send("",start(request,"PHONE",true),200).path("sessionId").asString()).isEqualTo(session);
        var binding = Map.of("accountId",Long.toString(owner));
        var question = send("/"+session+"/question",binding,200);
        assertThat(question.path("question").asString()).contains("星图");
        var answer = Map.of("accountId",Long.toString(owner),"revision",0,"requestId",UUID.randomUUID(),"points","查询用时间排序");
        var next = send("/"+session+"/answers",answer,200);
        assertThat(next.path("question").asString()).contains("时间排序");
        assertThat(next.has("outcome")).isFalse();
        assertThat(send("/"+session+"/answers",answer,200)).isEqualTo(next);
        var report = send("/"+session+"/complete",binding,200);
        assertThat(send("/"+session+"/complete",binding,200)).isEqualTo(report);
        assertThat(report.path("presentation").asString()).isEqualTo("未评估");
        assertThat(db.queryForObject("SELECT resume_snapshot IS NULL FROM diagnosis_session_context WHERE session_id=?",Boolean.class,UUID.fromString(session))).isTrue();
        assertThat(db.queryForObject("SELECT state::text FROM desktop_diagnoses WHERE session_id=?",String.class,UUID.fromString(session))).doesNotContain("星图","时间排序");
        assertThat(report.at("/findings/0/highlight").asString()).contains("时间排序");
        assertThat(report.path("pending").valueStream().map(JsonNode::asString)).contains("java-backend:api");
        assertThat(reports.learningRoute(owner,"java-backend").diagnosis().sessionId()).isEqualTo(UUID.fromString(session));
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,owner)).isEqualTo(1);
        verify(model,times(2)).completeJson(anyString(),any(),anyInt(),any(),any());
        login(owner+100000);
        send("/"+session+"/complete",binding,403);
        send("/"+session+"/complete",Map.of("accountId",Long.toString(owner+100000)),404);
    }


    @Test void editableResumeVideoSurvivesIdleSweepAndRejectsInventedEvidence() throws Exception {
        when(model.available()).thenReturn(true);
        db.update("""
                INSERT INTO resume_versions(account_id,version,draft_revision,content)
                VALUES (?,2,2,'{"experiences":[{"type":"PROJECT","context":"在课程中整理 SQL 查询方案。"}]}')
                """,owner);
        var request = UUID.randomUUID();
        String session = send("",start(request,"VIDEO",true),200).path("sessionId").asString();
        UUID id = UUID.fromString(session);
        var binding = Map.of("accountId",Long.toString(owner));
        var plan = json.readTree("""
                {"modules":["sql"],"capabilityId":"sql","question":"你如何比较两种查询方案？"}
                """);
        var invalid = json.readTree("""
                {"outcome":"PASSED","quote":"捏造的依据","basis":"很好","complete":true}
                """);
        var valid = json.readTree("""
                {"outcome":"PENDING","quote":"还未比较","basis":"需要进一步核验","complete":true}
                """);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any()))
                .thenAnswer(call -> {
                    assertThat(json.valueToTree(call.getArgument(1,Object.class)).path("resume").asString()).contains("课程中整理 SQL");
                    return plan;
                }).thenReturn(invalid,valid);
        send("/"+session+"/question",binding,200);
        assertThat(db.queryForObject("SELECT resume_version FROM diagnosis_session_context WHERE session_id=?",Long.class,id)).isEqualTo(2L);
        db.update("UPDATE realtime_sessions SET updated_at=now()-interval '31 minutes' WHERE id=?",id);
        context.getBean(com.fieldward.realtime.RealtimeSessionService.class).expire();
        assertThat(db.queryForObject("SELECT status FROM realtime_sessions WHERE id=?",String.class,id)).isEqualTo("PAUSED");
        send("/"+session+"/question",binding,200);
        var answer = Map.of("accountId",Long.toString(owner),"revision",0,"requestId",UUID.randomUUID(),"points","还未比较");
        send("/"+session+"/answers",answer,502);
        assertThat(db.queryForObject("SELECT revision FROM realtime_sessions WHERE id=?",Integer.class,id)).isZero();
        send("/"+session+"/complete",binding,409);
        send("/"+session+"/answers",answer,409);
        var retry = new java.util.HashMap<String,Object>(answer);
        retry.put("requestId",UUID.randomUUID());
        assertThat(send("/"+session+"/answers",retry,200).path("readyToFinish").asBoolean()).isTrue();
        verify(model,times(3)).completeJson(anyString(),any(),anyInt(),any(),any());
        var report=send("/"+session+"/complete",Map.of("accountId",Long.toString(owner),"presentation","建议调亮照明。"),200);
        assertThat(report.path("presentation").asString()).isEqualTo("建议调亮照明。");
        assertThat(report.path("pending").valueStream().map(JsonNode::asString)).contains("sql");
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=?",Integer.class,owner)).isEqualTo(1);
    }

    @Test void missingConsentOrUnavailableProviderCannotReserveCredits() throws Exception {
        send("",start(UUID.randomUUID(),"PHONE",false),400);
        send("",start(UUID.randomUUID(),"VIDEO",true),503);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=?",Integer.class,owner)).isZero();
    }
}
