package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;

class CapabilityChallengeTest extends PostgresIntegrationTest {
    @Autowired CapabilityChallenges challenges;
    @Autowired CapabilityService capabilities;
    @Autowired DiagnosisReports diagnosisReports;
    @Autowired JdbcTemplate db;

    @Test @Transactional void challengeRequiresLaterOwnedVerificationAndPreservesEvidence() {
        long owner=account(), other=account();
        var original=capabilities.recordEvidence(owner,"sql",new CapabilityService.EvidenceInput("DIAGNOSIS","report","NEEDS_PRACTICE"));
        var challenge=challenges.create(owner,"request",original.id(),"我认为判断有误");
        assertThat(challenge.status()).isEqualTo("PENDING");
        assertThat(challenges.create(owner,"request",original.id(),"我认为判断有误")).isEqualTo(challenge);
        assertThatThrownBy(() -> challenges.create(owner,"bad\0id",original.id(),"bad" )).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> challenges.create(owner,"request",original.id(),"different")).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> challenges.get(other,challenge.id())).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> challenges.resolve(owner,challenge.id(),original.id())).isInstanceOf(ResponseStatusException.class);
        var foreign=capabilities.recordEvidence(other,"sql",new CapabilityService.EvidenceInput("LEARNING","foreign","PASSED"));
        assertThatThrownBy(() -> challenges.resolve(owner,challenge.id(),foreign.id())).isInstanceOf(ResponseStatusException.class);
        var verified=capabilities.recordEvidence(owner,"sql",new CapabilityService.EvidenceInput("LEARNING","verify","PASSED"));
        assertThatThrownBy(() -> challenges.resolve(owner,challenge.id(),verified.id())).isInstanceOf(ResponseStatusException.class);
        long verification = db.queryForObject("INSERT INTO learning_verifications(account_id,capability_id,request_id,created_at) VALUES (?, 'sql','verify',clock_timestamp()) RETURNING id",Long.class,owner);
        assertThatThrownBy(() -> challenges.resolve(owner,challenge.id(),verified.id())).isInstanceOf(ResponseStatusException.class);
        challenges.bindVerification(owner, challenge.id(), verification);
        assertThatThrownBy(() -> challenges.bindVerification(other, challenge.id(), verification)).isInstanceOf(ResponseStatusException.class);
        db.update("UPDATE learning_verifications SET question='q',answer='a',outcome='PASSED',feedback='ok',evidence_id=? WHERE id=?",verified.id(),verification);
        var resolved=challenges.resolve(owner,challenge.id(),verified.id());
        assertThat(resolved.status()).isEqualTo("RESOLVED");
        assertThat(challenges.resolve(owner,challenge.id(),verified.id())).isEqualTo(resolved);
        assertThat(capabilities.history(owner,"sql")).containsExactly(original,verified);
    }
    @Test @Transactional void acceptsAccountOwnedSelfReportWithoutInventingCapabilities() {
        long owner=account(), other=account();
        var evidence=capabilities.recordEvidence(owner,"sql",new CapabilityService.EvidenceInput("SELF_REPORT","claim","PENDING"));
        assertThat(challenges.create(owner,"self",evidence.id(),"自评有误").capabilityId()).isEqualTo("sql");
        assertThatThrownBy(() -> challenges.create(other,"foreign",evidence.id(),"质疑")).isInstanceOf(ResponseStatusException.class);
    }
    @Test @Transactional void jobRequirementChallengeUsesRealSnapshotAndDoesNotInventEvidence() {
        long owner=account(), other=account();
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('challenge-source','source',true)");
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('challenge-source','one') RETURNING id",Long.class);
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'职位','熟悉 SQL；具备协作','https://example.invalid') RETURNING id",Long.class,job);
        db.update("INSERT INTO job_requirement_snapshots(job_version_id,status,requirements) VALUES (?,'READY',CAST(? AS jsonb))",version,"[{\"capabilityId\":\"sql\",\"title\":\"SQL\",\"sourceText\":\"熟悉 SQL\"},{\"capabilityId\":null,\"title\":\"其他\",\"sourceText\":\"具备协作\"}]");
        var challenge=challenges.createJob(owner,"job",version,"SQL","熟悉 SQL","sql","我有 SQL 经验");
        assertThat(challenge.capabilityId()).isEqualTo("sql");
        assertThat(challenge.status()).isEqualTo("PENDING");
        assertThat(challenges.createJob(owner,"job",version,"SQL","熟悉 SQL","sql","我有 SQL 经验")).isEqualTo(challenge);
        db.update("UPDATE job_sources SET authorized=false WHERE id='challenge-source'");
        assertThat(challenges.createJob(owner,"job",version,"SQL","熟悉 SQL","sql","我有 SQL 经验")).isEqualTo(challenge);
        db.update("UPDATE job_sources SET authorized=true WHERE id='challenge-source'");
        assertThatThrownBy(() -> challenges.get(other,challenge.id())).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> challenges.createJob(owner,"fake",version,"SQL","熟悉 SQL","java-backend:api","错")).isInstanceOf(ResponseStatusException.class);
        var unmapped=challenges.createJob(owner,"unmapped",version,"其他","具备协作",null,"需要澄清");
        assertThat(unmapped.capabilityId()).isNull();
        assertThatThrownBy(() -> challenges.selectCapability(other,unmapped.id(),"sql")).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> challenges.selectCapability(owner,unmapped.id(),"fake-skill")).isInstanceOf(ResponseStatusException.class);
        assertThat(challenges.selectCapability(owner,unmapped.id(),"sql").capabilityId()).isEqualTo("sql");
        assertThat(challenges.selectCapability(owner,unmapped.id(),"java-backend:api").capabilityId()).isEqualTo("java-backend:api");
        assertThat(challenges.createJob(owner,"unmapped",version,"其他","具备协作",null,"需要澄清").id()).isEqualTo(unmapped.id());
        assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=?",Integer.class,owner)).isZero();
    }
    @Test @Transactional void oldReportChallengeReferencesOnlyOwnedExactText() {
        long owner=account(), other=account();
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')",owner);
        long assessment=db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt,report) VALUES (?,1,'java-backend',?,'READY',1,CAST(? AS jsonb)) RETURNING id",Long.class,owner,"a".repeat(64),"{\"summary\":\"项目经验不足\"}");
        assertThatThrownBy(() -> challenges.createReport(other,"foreign",assessment,"项目经验不足","我有项目")).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> challenges.createReport(owner,"fake",assessment,"不存在的判断","我有项目")).isInstanceOf(ResponseStatusException.class);
        db.update("UPDATE career_assessments SET report=CAST(? AS jsonb) WHERE id=?", "{\"summary\":\"项目经验不足：\\\"甲\\\"\\n路径 C:\\\\tmp\"}",assessment);
        assertThat(challenges.createReport(owner,"escaped",assessment,"\"甲\"\n路径 C:\\tmp","我有项目").status()).isEqualTo("PENDING");
        var item=challenges.createReport(owner,"report",assessment,"项目经验不足","我有项目");
        assertThat(item.capabilityId()).isNull();
        assertThat(challenges.selectCapability(owner,item.id(),"sql").capabilityId()).isEqualTo("sql");
        assertThat(challenges.createReport(owner,"report",assessment,"项目经验不足","我有项目").id()).isEqualTo(item.id());
    }
    @Test @Transactional void diagnosisReportChallengeChecksOwnerAndDecodedReport() {
        long owner=account(), other=account(); var session=UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,'diagnosis-challenge','DIAGNOSIS','PHONE','COMPLETED')",session,owner);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'report','{}',CAST(? AS jsonb))",session,owner,"{\"sessionId\":\""+session+"\",\"directionId\":\"java-backend\",\"summary\":\"缺少项目经验\",\"findings\":[],\"pending\":[],\"routeTasks\":[],\"presentation\":\"暂无建议\"}");
        assertThat(diagnosisReports.list(owner)).hasSize(1);
        db.update("UPDATE diagnosis_reports SET report=CAST(? AS jsonb) WHERE session_id=?", "{\"summary\":\"" + "长".repeat(1500) + "具体结论\"}",session);
        assertThat(challenges.createDiagnosis(owner,"long",session,"长具体结论","有异议").status()).isEqualTo("PENDING");
        db.update("UPDATE diagnosis_reports SET report=CAST(? AS jsonb) WHERE session_id=?", "{\"sessionId\":\""+session+"\",\"directionId\":\"java-backend\",\"summary\":\"缺少项目经验\",\"findings\":[],\"pending\":[],\"routeTasks\":[],\"presentation\":\"暂无建议\"}",session);
        assertThat(diagnosisReports.list(other)).isEmpty();
        assertThatThrownBy(() -> challenges.createDiagnosis(other,"x",session,"缺少项目经验","有项目")).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> challenges.createDiagnosis(owner,"x",session,"无此结论","有项目")).isInstanceOf(ResponseStatusException.class);
        var item=challenges.createDiagnosis(owner,"x",session,"缺少项目经验","有项目");
        assertThat(item.capabilityId()).isNull();
        assertThat(challenges.selectCapability(owner,item.id(),"sql").capabilityId()).isEqualTo("sql");
        assertThat(challenges.createDiagnosis(owner,"x",session,"缺少项目经验","有项目").id()).isEqualTo(item.id());
    }
    @Test @Transactional void reportVerificationDisclosesOwnedGroundedOutcomeAndPreservesOriginal() {
        long owner=account(), other=account();
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')",owner);
        long assessment=db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt,report) VALUES (?,1,'java-backend',?,'READY',1,CAST(? AS jsonb)) RETURNING id",Long.class,owner,"b".repeat(64),"{\"summary\":\"项目经验不足\"}");
        var challenge=challenges.createReport(owner,"revision",assessment,"项目经验不足","有异议");
        challenges.selectCapability(owner,challenge.id(),"sql");
        long verification=db.queryForObject("INSERT INTO learning_verifications(account_id,capability_id,request_id,created_at) VALUES (?,'sql','revision',clock_timestamp()) RETURNING id",Long.class,owner);
        challenges.bindVerification(owner,challenge.id(),verification);
        var evidence=capabilities.recordEvidence(owner,"sql",new CapabilityService.EvidenceInput("LEARNING",Long.toString(verification),"NEEDS_PRACTICE"));
        db.update("UPDATE learning_verifications SET question='q',answer='a',outcome='NEEDS_PRACTICE',feedback='索引解释不完整',evidence_id=? WHERE id=?",evidence.id(),verification);
        var revised=challenges.resolve(owner,challenge.id(),evidence.id());
        assertThat(revised.verificationOutcome()).isEqualTo("NEEDS_PRACTICE");
        assertThat(revised.verificationFeedback()).isEqualTo("索引解释不完整");
        assertThat(revised.verificationQuestion()).isEqualTo("q");
        assertThat(revised.status()).isEqualTo("CAPABILITY_VERIFIED");
        assertThat(challenges.resolve(owner,challenge.id(),evidence.id())).isEqualTo(revised);
        var followup=challenges.followup(owner,challenge.id(),"followup");
        assertThat(followup.status()).isEqualTo("PENDING");
        assertThat(followup.reportExcerpt()).isEqualTo("项目经验不足");
        assertThat(followup.capabilityId()).isEqualTo("sql");
        assertThat(challenges.followup(owner,challenge.id(),"followup")).isEqualTo(followup);
        assertThatThrownBy(() -> challenges.followup(other,challenge.id(),"foreign")).isInstanceOf(ResponseStatusException.class);
        assertThat(challenges.get(owner,challenge.id())).isEqualTo(revised);

        assertThatThrownBy(() -> challenges.get(other,challenge.id())).isInstanceOf(ResponseStatusException.class);
        assertThat(db.queryForObject("SELECT report->>'summary' FROM career_assessments WHERE id=?",String.class,assessment)).isEqualTo("项目经验不足");
    }
    private long account() { return db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?, 'test','x','STUDENT') RETURNING id", Long.class,UUID.randomUUID()+"@test.invalid"); }
}
