package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Exercises application persistence with synthetic documents and a mocked model, not realtime media. */
class ExperiencedJourneyIntegrationTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired CareerPlans plans;
    @Autowired DiagnosisSessions diagnosis;
    @Autowired DiagnosisReports diagnosisReports;
    @Autowired InterviewReports interviewReports;
    @Autowired InterviewSessions interviewSessions;
    @Autowired MentorTurns turns;
    @Autowired com.fieldward.resume.ResumeUpdateService resumeUpdates;
    @Autowired com.fieldward.realtime.RealtimeSessionService realtime;
    @Autowired org.springframework.context.ApplicationContext application;
    @Autowired JsonMapper json;
    @MockitoBean MentorModel model;

    @Test void uploadedProjectDiagnosisInterviewReviewAndEvidenceUpdatePreserveOriginal() throws Exception {
        long owner=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'项目用户','x','STUDENT') RETURNING id",Long.class,UUID.randomUUID()+"@test.invalid");
        byte[] original;
        try (var document=new org.apache.poi.xwpf.usermodel.XWPFDocument(); var output=new ByteArrayOutputStream()) {
            document.createParagraph().createRun().setText("SpringBoot project: built REST endpoints for a school library.");
            document.write(output); original=output.toByteArray();
        }
        var file=com.fieldward.resume.ResumeUpload.read(new MockMultipartFile("file","project.docx","application/vnd.openxmlformats-officedocument.wordprocessingml.document",original));
        assertThat(file.text()).contains("SpringBoot project");
        var submissions=Class.forName("com.fieldward.resume.ResumeSubmissions");
        var upload=submissions.getDeclaredMethod("submitUpload",long.class,String.class,com.fieldward.resume.ResumeUpload.class); upload.setAccessible(true);
        String request=UUID.randomUUID().toString();
        upload.invoke(application.getBean(submissions),owner,request,file);
        assertThat(db.queryForObject("SELECT file_bytes FROM resume_uploads WHERE account_id=? AND request_id=CAST(? AS uuid)",byte[].class,owner,request)).containsExactly(original);
        var converted=resumeUpdates.convertUpload(owner,1,1,0);
        assertThat(converted.version()).isEqualTo(2);
        assertThat(converted.needsSupplement()).isFalse();

        when(model.available()).thenReturn(true);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenAnswer(invocation -> {
            var input=(java.util.Map<?,?>)invocation.getArgument(1);
            var requirements=(List<?>)input.get("requirements");
            var skills=requirements.stream().map(v -> java.util.Map.of("id",((java.util.Map<?,?>)v).get("id"),"level","MISSING","quote","","technology","","foundation","")).toList();
            return json.valueToTree(java.util.Map.of("skills",skills,"topics",List.of()));
        });
        plans.start(owner,2,"java-backend");
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        CareerPlans.Summary current;
        do { current=plans.current(owner); if(current!=null && current.status()!=CareerMapper.Status.ANALYZING) break; Thread.sleep(25); }
        while(System.nanoTime()<deadline);
        assertThat(current.status()).isEqualTo(CareerMapper.Status.READY);
        var diagnosisSession=diagnosis.start(owner,"java-backend","PHONE",UUID.randomUUID().toString());
        assertThat(diagnosisReports.context(owner,diagnosisSession.id()).resume()).contains("SpringBoot project");
        realtime.finish(owner,diagnosisSession.id(),"diagnosis-finish");
        diagnosisReports.complete(owner,diagnosisSession.id(),"diagnosis-report",new DiagnosisReports.Input("java-backend","模拟诊断",List.of(new DiagnosisReports.Finding("sql","NEEDS_PRACTICE","索引回答不完整")),null));

        // The report and findings are synthetic: this does not validate live voice/video or a model assessment.
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('lever-weride','企业官网',true) ON CONFLICT(id) DO UPDATE SET authorized=true");
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('lever-weride',?) RETURNING id",Long.class,UUID.randomUUID().toString());
        long jobVersion=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'Java 后端实习','REST API 与 SQL','https://jobs.lever.co/weride/example') RETURNING id",Long.class,job);
        var interview=interviewSessions.start(owner,"PHONE",UUID.randomUUID().toString(),2L,jobVersion,null);
        var interviewContext=interviewSessions.context(owner,interview.id());
        assertThat(interviewContext.jobRequirements()).contains("SQL");
        assertThat(interviewContext.resume()).contains("SpringBoot project");
        realtime.finish(owner,interview.id(),"interview-finish");
        var input=new InterviewReports.Input("Java 后端实习","练习总结",List.of(new InterviewReports.Topic("如何选择索引？","依据查询条件选择索引","能够解释基本取舍")),List.of(new InterviewReports.Finding("sql","PASSED",0)));
        var report=interviewReports.complete(owner,interview.id(),"interview-report",input);
        assertThat(interviewReports.complete(owner,interview.id(),"interview-report",input)).isEqualTo(report);
        var review=interviewReports.openTopic(owner,interview.id(),0);
        assertThat(interviewReports.openTopic(owner,interview.id(),0).id()).isEqualTo(review.id());
        assertThat(turns.history(owner,Long.valueOf(review.id()),null,null,true).turns().getFirst().mentorReply()).contains("索引");
        long evidence=db.queryForObject("SELECT id FROM capability_evidence WHERE account_id=? AND source_type='INTERVIEW' AND source_id=? AND capability_id='sql'",Long.class,owner,interview.id().toString());
        assertThat(db.queryForObject("SELECT count(*) FROM resume_evidence_outbox WHERE account_id=? AND evidence_id=?",Integer.class,owner,evidence)).isEqualTo(1);
        var worker=Class.forName("com.fieldward.resume.ResumeEvidenceWorker");
        var process=worker.getDeclaredMethod("process"); process.setAccessible(true); process.invoke(application.getBean(worker));
        assertThat(db.queryForObject("SELECT completed_at IS NOT NULL FROM resume_evidence_outbox WHERE account_id=? AND evidence_id=?",Boolean.class,owner,evidence)).isTrue();
        String updated=db.queryForObject("SELECT content::text FROM resume_versions WHERE account_id=? ORDER BY version DESC LIMIT 1",String.class,owner);
        assertThat(updated).contains("SpringBoot project","SQL");
        var content=json.readTree(updated);
        assertThat(content.path("experiences").size()).isEqualTo(1);
        assertThat(content.path("experiences").get(0).path("title").asString()).isEqualTo("原件正文（请核对并整理）");
        assertThat(db.queryForObject("SELECT max(version) FROM resume_versions WHERE account_id=?",Long.class,owner)).isEqualTo(3L);
        assertThat(db.queryForObject("SELECT count(*) FROM mentor_turns WHERE conversation_id=(SELECT id FROM mentor_main_conversations WHERE account_id=?) AND mentor_reply LIKE '%简历%'",Integer.class,owner)).isGreaterThan(0);
        assertThat(db.queryForObject("SELECT file_bytes FROM resume_uploads WHERE account_id=? AND request_id=CAST(? AS uuid)",byte[].class,owner,request)).containsExactly(original);
    }
}
