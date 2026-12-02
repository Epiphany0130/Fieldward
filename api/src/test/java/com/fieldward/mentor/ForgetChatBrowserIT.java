package com.fieldward.mentor;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;

class ForgetChatBrowserIT {
    @TempDir Path temp;

    @Test void anotherOwnedCopyBlocksTheWholeConfirmation() throws Exception {
        try (var db = EmbeddedPostgres.start(); var context = LocalForgetSandbox.start(db)) {
            var fixture = context.getBean(LocalForgetSandbox.Fixture.class);
            var requests = context.getBean(ForgetRequestService.class);
            var jdbc = context.getBean(JdbcTemplate.class);
            jdbc.update("""
                    INSERT INTO mentor_files(conversation_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes)
                    SELECT conversation_id,gen_random_uuid(),'still-needed.pdf',content_type,sha256,extracted_text,file_bytes
                    FROM mentor_files WHERE id=? AND conversation_id=?
                    """, fixture.selectedFile(), fixture.conversation());
            var scope = fixture.scope();
            var preview = requests.propose(fixture.owner(), LocalForgetSandbox.REQUEST, scope);
            assertThat(preview.sharedSources()).extracting(ForgetRequestService.SharedSource::type).containsExactly("file");
            assertThatThrownBy(() -> requests.confirm(fixture.owner(), preview.id(), scope, true))
                    .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_files WHERE conversation_id=?", Integer.class, fixture.conversation())).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM resume_versions WHERE account_id=? AND version=2", Integer.class, fixture.owner())).isOne();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_memory_notes WHERE id=?", Integer.class, fixture.note())).isOne();
        }
    }

    @Test void resumeReferencedByAnInterviewCannotBeCleared() throws Exception {
        try (var db = EmbeddedPostgres.start(); var context = LocalForgetSandbox.start(db)) {
            var fixture = context.getBean(LocalForgetSandbox.Fixture.class);
            var requests = context.getBean(ForgetRequestService.class);
            var jdbc = context.getBean(JdbcTemplate.class);
            UUID interview = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status)
                    VALUES (?,?,?,'INTERVIEW','PHONE','ACTIVE')
                    """, interview, fixture.owner(), interview.toString());
            jdbc.update("""
                    INSERT INTO interview_session_context(session_id,account_id,resume_version,direction_id)
                    VALUES (?,?,2,'java-backend')
                    """, interview, fixture.owner());
            var scope = fixture.scope();
            var preview = requests.propose(fixture.owner(), LocalForgetSandbox.REQUEST, scope);
            assertThat(preview.references()).extracting(ForgetRequestService.Reference::type).contains("interview_session_context");
            assertThatThrownBy(() -> requests.confirm(fixture.owner(), preview.id(), scope, true))
                    .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
            assertThat(jdbc.queryForObject("SELECT resume_version FROM interview_session_context WHERE session_id=?", Long.class, interview)).isEqualTo(2L);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_files WHERE id=?", Integer.class, fixture.selectedFile())).isOne();
        }
    }

    @Test void changedFixtureOcrRollsBackAllOriginalsAndConfirmation() throws Exception {
        try (var db = EmbeddedPostgres.start(); var context = LocalForgetSandbox.start(db)) {
            var fixture = context.getBean(LocalForgetSandbox.Fixture.class);
            var requests = context.getBean(ForgetRequestService.class);
            var jdbc = context.getBean(JdbcTemplate.class);
            var scope = fixture.scope();
            var preview = requests.propose(fixture.owner(), LocalForgetSandbox.REQUEST, scope);
            jdbc.update("UPDATE mentor_document_ocr SET body='replacement fixture' WHERE account_id=? AND sha256=?",
                    fixture.owner(), fixture.fileHash());
            assertThatThrownBy(() -> requests.confirm(fixture.owner(), preview.id(), scope, true))
                    .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_files WHERE id=?", Integer.class, fixture.selectedFile())).isOne();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM resume_versions WHERE account_id=? AND version=2", Integer.class, fixture.owner())).isOne();
            assertThat(jdbc.queryForObject("SELECT confirmed_at IS NULL FROM mentor_forget_requests WHERE id=?::uuid", Boolean.class, preview.id())).isTrue();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"draft", "version"})
    void retainedResumeCopyRejectsEarlierConsent(String copy) throws Exception {
        try (var db = EmbeddedPostgres.start(); var context = LocalForgetSandbox.start(db)) {
            var fixture = context.getBean(LocalForgetSandbox.Fixture.class);
            var requests = context.getBean(ForgetRequestService.class);
            var jdbc = context.getBean(JdbcTemplate.class);
            var scope = fixture.scope();
            var preview = requests.propose(fixture.owner(), LocalForgetSandbox.REQUEST, scope);
            if (copy.equals("draft")) {
                jdbc.update("""
                        INSERT INTO resume_drafts(account_id,revision,content)
                        SELECT account_id,1,content || '{"layout":{"theme":"RULED"}}'::jsonb
                        FROM resume_versions WHERE account_id=? AND version=2
                        """, fixture.owner());
            } else {
                jdbc.update("""
                        INSERT INTO resume_versions(account_id,version,draft_revision,content)
                        SELECT account_id,4,4,content || '{"layout":{"theme":"RULED"}}'::jsonb
                        FROM resume_versions WHERE account_id=? AND version=2
                        """, fixture.owner());
            }
            assertThatThrownBy(() -> requests.confirm(fixture.owner(), preview.id(), scope, true))
                    .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                        assertThat(e.getStatusCode().value()).isEqualTo(409);
                        assertThat(e.getReason()).contains("副本");
                    });
            assertThat(jdbc.queryForObject("SELECT count(*) FROM resume_versions WHERE account_id=? AND version=2", Integer.class, fixture.owner())).isOne();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_files WHERE id=?", Integer.class, fixture.selectedFile())).isOne();
            var resumes = context.getBean(MentorResumeMapper.class).search(fixture.conversation(),"violetfixtureresume");
            assertThat(resumes).hasSize(copy.equals("draft") ? 1 : 2);
            if (!copy.equals("version"))
                assertThat(jdbc.queryForObject("SELECT content->'profile'->>'name' FROM resume_drafts WHERE account_id=?", String.class, fixture.owner())).isEqualTo("VioletFixtureResume");
        }
    }

    @Test void restoredVersionAndDraftRemainVisibleAndChatExplainsConflict() throws Exception {
        try (var db = EmbeddedPostgres.start(); var context = LocalForgetSandbox.start(db)) {
            var fixture = context.getBean(LocalForgetSandbox.Fixture.class);
            runBrowser(context, fixture, "forget-chat-copy");
            var resumes = context.getBean(MentorResumeMapper.class);
            assertThat(resumes.search(fixture.conversation(), "violetfixtureresume")).hasSize(2);
            assertThat(context.getBean(JdbcTemplate.class).queryForObject(
                    "SELECT content->'profile'->>'name' FROM resume_drafts WHERE account_id=?", String.class, fixture.owner()))
                    .isEqualTo("VioletFixtureResume");
        }
    }

    @Test void confirmedFixtureDisappearsFromBrowserSearchAndModelContext() throws Exception {
        try (var db = EmbeddedPostgres.start(); var context = LocalForgetSandbox.start(db)) {
            var fixture = context.getBean(LocalForgetSandbox.Fixture.class);
            var turns = context.getBean(MentorTurnMapper.class);
            var memory = context.getBean(MentorMemory.class);
            var jdbc = context.getBean(JdbcTemplate.class);
            long conversation = fixture.conversation();
            var probe = new MentorTurnMapper.StoredTurn(Long.MAX_VALUE, conversation, UUID.randomUUID().toString(),
                    "请回忆第2版简历和样本", null, MentorTurnMapper.Status.STREAMING, 1, null, null, "[]");
            var resumes = context.getBean(MentorResumeMapper.class);
            var files = context.getBean(MentorMemoryMapper.class);
            assertThat(memory.retrieve(probe, Set.of()).prompt()).contains("VioletFixtureOCR", "VioletFixtureResume");
            assertThat(resumes.search(conversation, "violetfixtureresume")).hasSize(1);
            var original = files.original(fixture.otherConversation(), fixture.otherFile());
            assertThat(turns.recall(conversation, null, Long.MAX_VALUE, "violetfixture")).hasSize(2);
            runBrowser(context, fixture, "forget-chat");
            assertThat(turns.recall(conversation, null, Long.MAX_VALUE, "violetfixture")).isEmpty();
            assertThat(memory.retrieve(probe, Set.of()).prompt()).doesNotContain("VioletFixture");
            assertThat(resumes.search(conversation, "violetfixtureresume")).isEmpty();
            assertThat(files.original(conversation, fixture.selectedFile())).isNull();
            assertThat(files.original(fixture.otherConversation(), fixture.otherFile()).bytes()).containsExactly(original.bytes());
            assertThat(files.recallFiles(fixture.otherConversation(), "violetfixtureocr")).extracting(MentorMemoryMapper.FileExcerpt::body)
                    .containsExactly("VioletFixtureOCR");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_document_ocr WHERE account_id=? AND sha256=?",
                    Integer.class, fixture.owner(), fixture.fileHash())).isZero();
            assertThat(resumes.catalog(conversation, null, 8)).extracting(MentorResumeMapper.Item::version).containsExactly(3L,1L);
            assertThatThrownBy(() -> memory.sourceMessage(fixture.owner(),fixture.origin()))
                    .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(404));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_turns WHERE conversation_id=? AND sources::text LIKE '%VioletFixture%'",
                    Integer.class, conversation)).isZero();
            assertThat(turns.recall(fixture.otherConversation(), null, Long.MAX_VALUE, "violetfixture")).hasSize(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_forget_requests WHERE account_id=? AND confirmed_at IS NOT NULL", Integer.class, fixture.owner())).isOne();
        }
    }
    @Test void uploadedHistoricalResumeCanBeForgottenFromTheOrdinaryPicker() throws Exception {
        try (var db = EmbeddedPostgres.start(); var context = LocalForgetSandbox.start(db)) {
            var fixture = context.getBean(LocalForgetSandbox.Fixture.class);
            runBrowser(context, fixture, "forget-chat-upload");
            var jdbc = context.getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForList("SELECT version FROM resume_versions WHERE account_id=? ORDER BY version",
                    Long.class, fixture.owner())).containsExactly(1L, 2L, 3L, 5L);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM resume_uploads WHERE account_id=?", Integer.class,
                    fixture.owner())).isZero();
        }
    }

    private void runBrowser(org.springframework.context.ConfigurableApplicationContext context,
                            LocalForgetSandbox.Fixture fixture, String scenario) throws Exception {
        var port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
        var driver = Path.of("..", "realtime-service", "browser-test", "product-diagnosis-e2e.mjs").toAbsolutePath();
        var builder = new ProcessBuilder("node", driver.toString(), Integer.toString(port), scenario);
        builder.environment().put("FIELDWARD_TEST_EMAIL", LocalForgetSandbox.EMAIL);
        builder.environment().put("FIELDWARD_TEST_PASSWORD", fixture.password());
        builder.environment().put("FIELDWARD_REALTIME_SECRET", UUID.randomUUID().toString());
        if (scenario.equals("forget-chat-upload"))
            builder.environment().put("FIELDWARD_TEST_SCAN", java.util.Base64.getEncoder().encodeToString(
                    LocalForgetSandbox.samplePdf("Archived sample")));
        var log = temp.resolve("browser.log");
        var process = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertThat(process.waitFor(75, TimeUnit.SECONDS)).as("Chrome timed out").isTrue();
            assertThat(process.exitValue()).as("%s", Files.readString(log)).isZero();
        } finally {
            var descendants = process.descendants().toList();
            process.destroyForcibly();
            descendants.forEach(ProcessHandle::destroyForcibly);
        }
    }

}
