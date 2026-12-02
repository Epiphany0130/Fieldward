package com.fieldward.jobs;

import com.fieldward.mentor.MentorModel;
import jakarta.servlet.Filter;
import java.io.ByteArrayOutputStream;
import java.util.Map;
import java.util.UUID;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.*;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.*;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class UploadedResumeJobAnalysisTest extends JobAnalysisIntegrationTest {
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate db;
    @Autowired WebApplicationContext context;
    @Autowired Filter springSecurityFilterChain;
    @Autowired PasswordEncoder passwords;
    @MockitoBean MentorModel model;
    MockMvc mvc;
    MockHttpSession login;
    JsonNode csrf;
    long owner, version;
    @BeforeEach void setup() throws Exception {
        mvc=MockMvcBuilders.webAppContextSetup(context).addFilters(springSecurityFilterChain).build();
        String email=UUID.randomUUID()+"@test.invalid";
        owner=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'练习生',?,'STUDENT') RETURNING id",Long.class,email,passwords.encode("fixture-password"));
        UUID id=UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','COMPLETED')",id,owner,id.toString());
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'fixture','{}','{}')",id,owner);
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('lever-weride','fixture',true) ON CONFLICT(id) DO UPDATE SET authorized=true");
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('lever-weride',?) RETURNING id",Long.class,UUID.randomUUID().toString());
        version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'测试岗位','项目经验','https://jobs.lever.co/weride/test') RETURNING id",Long.class,job);
        login=new MockHttpSession(); csrf=token();
        login=(MockHttpSession)mvc.perform(post("/api/auth/login").session(login).header(csrf.path("headerName").asString(),csrf.path("token").asString())
                .contentType("application/json").content(json.writeValueAsString(Map.of("email",email,"password","fixture-password"))))
                .andExpect(status().isOk()).andReturn().getRequest().getSession(false);
        csrf=token();
        when(model.available()).thenReturn(true);
    }
    private JsonNode token() throws Exception {
        return json.readTree(mvc.perform(get("/api/auth/csrf").session(login)).andReturn().getResponse().getContentAsByteArray());
    }
    private void upload(String extension,String content) throws Exception {
        var bytes=new ByteArrayOutputStream();
        if (extension.equals("docx")) {
            try (var doc=new XWPFDocument()) { doc.createParagraph().createRun().setText(content); doc.write(bytes); }
        } else {
            try (var doc=new PDDocument()) {
                var page=new PDPage(); doc.addPage(page);
                if (!content.isEmpty()) try (var stream=new PDPageContentStream(doc,page)) {
                    stream.beginText(); stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA),12);
                    stream.newLineAtOffset(20,740); stream.showText(content); stream.endText();
                }
                doc.save(bytes);
            }
        }
        mvc.perform(multipart("/api/resume/upload").file(new MockMultipartFile("file","fixture."+extension,
                "application/octet-stream",bytes.toByteArray())).param("accountId",Long.toString(owner)).param("requestId",UUID.randomUUID().toString())
                .session(login).header(csrf.path("headerName").asString(),csrf.path("token").asString())).andExpect(status().isOk());
    }
    private ResultActions analyze() throws Exception {
        return mvc.perform(post("/api/jobs/personal-analysis/"+version).session(login).contentType("application/json")
                .header(csrf.path("headerName").asString(),csrf.path("token").asString()).content(json.writeValueAsString(Map.of("accountId",Long.toString(owner)))));
    }
    private JsonNode listed() throws Exception {
        var response=mvc.perform(get("/api/jobs/matches").session(login)).andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).valueStream()
                .filter(item -> item.path("match").path("jobVersion").asLong()==version).findFirst().orElseThrow();
    }
    private void checkAnalysis(String quote) throws Exception {
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenAnswer(call -> {
            var input=json.valueToTree((Object)call.getArgument(1));
            assertThat(input.path("resume").asString()).contains(quote).doesNotContain("contact@example.invalid");
            return json.readTree("{\"clauses\":[{\"text\":\"项目经验\",\"kind\":\"PROJECT\"}],\"percent\":100,\"findings\":[{\"requirement\":\"项目经验\",\"status\":\"SELF_REPORTED\",\"evidenceIds\":[],\"resumeQuote\":\""+quote+"\"}]}");
        });
        analyze().andExpect(status().isOk()).andExpect(jsonPath("$.findings[0].resumeQuote").value(quote)).andExpect(jsonPath("$.percent").isEmpty());
        var cached=listed().path("personalAnalysis");
        assertThat(cached.path("findings").path(0).path("resumeQuote").asString()).isEqualTo(quote);
        assertThat(cached.path("percent").isNull()).isTrue();
    }
    @ParameterizedTest @ValueSource(strings={"docx","pdf"}) void listAndAnalysisUseTheUploadedText(String extension) throws Exception {
        upload(extension,"Built payment reconciliation contact@example.invalid");
        assertThat(listed().path("personalAnalysis").isNull()).isTrue();
        checkAnalysis("Built payment reconciliation");
    }
    @Test void scannedPdfWaitsForItsOwnersOcrBeforeModelOrCredit() throws Exception {
        upload("pdf","");
        String hash=db.queryForObject("SELECT sha256 FROM resume_uploads WHERE account_id=?",String.class,owner);
        long other=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'other','x','STUDENT') RETURNING id",Long.class,UUID.randomUUID()+"@test.invalid");
        db.update("INSERT INTO mentor_document_ocr(account_id,sha256,status,attempt,available_at,body) VALUES (?,?,'READY',1,now(),'other resume')",other,hash);
        assertThat(listed().path("personalAnalysis").isNull()).isTrue();
        analyze().andExpect(status().isConflict());
        verify(model,never()).completeJson(anyString(),any(),anyInt(),any(),any());
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=?",Integer.class,owner)).isZero();
        db.update("INSERT INTO mentor_document_ocr(account_id,sha256,status,attempt,available_at,body) VALUES (?,?,'READY',1,now(),'OCR payment reconciliation')",owner,hash);
        checkAnalysis("OCR payment reconciliation");
    }
}
