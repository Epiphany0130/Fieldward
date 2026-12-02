package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import com.fieldward.account.AccountPrincipal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DirectionDiagnosisRouteTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired CareerController career;
    @Autowired JsonMapper json;

    @Test void onlyTheNewestOwnedReportForTheSelectedDirectionMakesItsRoutePersonal() {
        long student = student(), other = student();
        target(student,"java-backend");
        target(other,"java-backend");
        report(other, "java-backend", "其他账号", 10);
        report(student, "data-engineering", "其他方向", 11);
        var baseOrder = db.queryForList("""
                SELECT capability_id FROM career_route_items WHERE direction_id='java-backend'
                AND version=(SELECT max(version) FROM career_route_versions WHERE direction_id='java-backend') ORDER BY position
                """, String.class);
        db.update("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,?,'LEARNING','exercise','NEEDS_PRACTICE')",
                student,baseOrder.getLast());
        JsonNode catalog = route(student,"java-backend");
        assertThat(catalog.path("capabilities").valueStream().map(item -> item.path("capabilityId").asString()).toList()).isEqualTo(baseOrder);
        assertThat(catalog.path("capabilities").get(baseOrder.size()-1).path("currentOutcome").asString()).isEqualTo("NEEDS_PRACTICE");
        assertThat(catalog.path("capabilities").size()).isPositive();
        assertThat(catalog.has("diagnosis")).isTrue();
        assertThat(catalog.path("diagnosis").isNull()).isTrue();
        report(student,"java-backend","最近诊断", 9);
        report(student,"java-backend","先前诊断", 8);
        var result = route(student,"java-backend");
        assertThat(result.at("/capabilities/0/capabilityId").asString()).isEqualTo(baseOrder.getLast());
        assertThat(result.path("accountId").asString()).isEqualTo(Long.toString(student));
        assertThat(result.at("/diagnosis/summary").asString()).isEqualTo("最近诊断");
        assertThat(result.at("/diagnosis/presentation").asString()).isEqualTo("未评估");
        assertThat(route(student,"data-engineering").path("diagnosis").isNull()).isTrue();
        target(student,"data-engineering");
        assertThat(route(student,"java-backend").path("diagnosis").isNull()).isTrue();
        assertThat(route(student,"data-engineering").at("/diagnosis/summary").asString()).isEqualTo("其他方向");
    }

    private JsonNode route(long student, String direction) {
        var principal = mock(AccountPrincipal.class);
        when(principal.accountId()).thenReturn(student);
        return json.valueToTree(career.route(principal,direction));
    }
    private long student() {
        long id = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'Student','x','STUDENT') RETURNING id",
                Long.class,UUID.randomUUID()+"@test.invalid");
        db.update("INSERT INTO resume_versions(account_id,version,content) VALUES (?,1,'{}')",id);
        return id;
    }
    private void target(long owner,String direction) {
        long assessment = db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt) VALUES (?,1,?,?,'WAITING_TEXT',1) RETURNING id",
                Long.class,owner,direction,"a".repeat(64));
        db.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?) ON CONFLICT(account_id) DO UPDATE SET assessment_id=excluded.assessment_id",owner,assessment);
    }
    private void report(long owner,String direction,String summary,int hour) {
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status,finish_request) VALUES (?,?,?,'DIAGNOSIS','PHONE','COMPLETED',?)",id,owner,id.toString(),id.toString());
        db.update("INSERT INTO diagnosis_session_context(session_id,direction_id) VALUES (?,?)",id,direction);
        var report = new DiagnosisReports.Report(id,direction,summary,List.of(),List.of("sql"),List.of("练习 SQL"),"未评估");
        db.update("INSERT INTO diagnosis_reports(account_id,session_id,request_id,input,report,created_at) VALUES (?,?,?,'{}',CAST(? AS jsonb),?)",
                owner,id,id.toString(),json.writeValueAsString(report),OffsetDateTime.parse("2026-01-01T00:00:00Z").plusHours(hour));
    }
}
