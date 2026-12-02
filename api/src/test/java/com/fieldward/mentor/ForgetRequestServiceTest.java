package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;

class ForgetRequestServiceTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired tools.jackson.databind.json.JsonMapper json;
    @Autowired ForgetRequestService service;
    @Autowired MentorLibraryController controller;
    @Autowired ChatForgetRequests chat;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
    @Autowired MentorGenerationBarrier generationBarrier;
    @Autowired javax.sql.DataSource dataSource;
    @Autowired com.fieldward.credits.CreditService credits;

    @Test
    void previewIsBoundToExplicitOwnedObjectsAndConfirmRemovesSelectedNote() {
        long owner = account("forget-owner"), other = account("forget-other");
        long conversation = conversation(owner), otherConversation = conversation(other);
        long selected = note(conversation, "private fact"), retained = note(conversation, "unrelated");
        long otherNote = note(otherConversation, "private fact");
        var scope = new ForgetRequestService.Scope(List.of(selected), List.of(), List.of(), List.of());
        assertThatThrownBy(() -> service.propose(owner, "forget", new ForgetRequestService.Scope(List.of(otherNote), List.of(), List.of(), List.of())))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.propose(owner, "forget", new ForgetRequestService.Scope(List.of(selected, selected), List.of(), List.of(), List.of())))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.propose(owner, "forget", new ForgetRequestService.Scope(List.of(), List.of(), List.of(), List.of())))
                .isInstanceOf(ResponseStatusException.class);
        var proposal = service.propose(owner, "sensitive description", scope);
        assertThat(proposal.scope()).isEqualTo(scope);
        assertThat(proposal.objects()).extracting(ForgetRequestService.PreviewObject::description).contains("private fact");
        assertThat(jdbc.queryForObject("SELECT proposed_scope::text FROM mentor_forget_requests WHERE id=?::uuid", String.class, proposal.id())).contains(Long.toString(selected));
        assertThat(jdbc.queryForObject("SELECT row_to_json(r)::text FROM mentor_forget_requests r WHERE id=?::uuid", String.class, proposal.id())).doesNotContain("private fact", "sensitive description");
        assertThatThrownBy(() -> service.confirm(other, proposal.id(), scope, true)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.confirm(owner, proposal.id(), new ForgetRequestService.Scope(List.of(retained), List.of(), List.of(), List.of()), true)).isInstanceOf(ResponseStatusException.class);
        service.confirm(owner, proposal.id(), scope, true);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_memory_notes WHERE id=?", Integer.class, selected)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_memory_notes WHERE id=?", Integer.class, retained)).isEqualTo(1);
        assertThatThrownBy(() -> service.confirm(owner, proposal.id(), scope, true)).isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void confirmationInvalidatesInFlightOutputAndPreservesUnselectedContent() throws Exception {
        long owner = account("forget-generation"), conversation = conversation(owner);
        long selected = note(conversation, "secret"), retained = note(conversation, "unrelated");
        long streaming = jdbc.queryForObject("INSERT INTO mentor_turns(conversation_id,request_id,student_message,status,attempt,lease_until) VALUES (?,?,'unrelated question','STREAMING',1,now()+interval '1 minute') RETURNING id", Long.class, conversation, java.util.UUID.randomUUID());
        var scope = new ForgetRequestService.Scope(List.of(selected), List.of(), List.of(), List.of());
        var proposal = service.propose(owner, "forget", scope);
        long epoch = jdbc.queryForObject("SELECT generation_epoch FROM mentor_main_conversations WHERE id=?", Long.class, conversation);
        service.confirm(owner, proposal.id(), scope, true);
        assertThat(generationBarrier.withCurrentEpoch(conversation, epoch, () -> { throw new AssertionError("stale output emitted"); })).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM mentor_turns WHERE id=?", String.class, streaming)).isEqualTo("INTERRUPTED");
        assertThat(jdbc.queryForObject("SELECT body FROM mentor_memory_notes WHERE id=?", String.class, retained)).isEqualTo("unrelated");
    }

    @Test
    void confirmationWaitsForWriterAndRejectsItsChangedSnapshot() throws Exception {
        long owner = account("forget-writer"), conversation = conversation(owner);
        long selected = note(conversation, "before");
        var scope = new ForgetRequestService.Scope(List.of(selected), List.of(), List.of(), List.of());
        var proposal = service.propose(owner, "forget", scope);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            int pid;
            try (var q = connection.createStatement(); var rs = q.executeQuery("SELECT pg_backend_pid()")) { rs.next(); pid = rs.getInt(1); }
            try (var q = connection.prepareStatement("SELECT id FROM mentor_main_conversations WHERE id=? FOR SHARE")) { q.setLong(1, conversation); q.executeQuery().close(); }
            var confirmation = executor.submit(() -> service.confirm(owner, proposal.id(), scope, true));
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            boolean blocked = false;
            while (System.nanoTime() < deadline && !blocked) {
                blocked = Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)))", Boolean.class, pid));
                if (!blocked) Thread.sleep(10);
            }
            assertThat(blocked).isTrue();
            try (var q = connection.prepareStatement("UPDATE mentor_memory_notes SET body='after' WHERE id=?")) { q.setLong(1, selected); q.executeUpdate(); }
            connection.commit();
            assertThatThrownBy(() -> confirmation.get(5, java.util.concurrent.TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ResponseStatusException.class)
                    .satisfies(e -> assertThat(((ResponseStatusException) e.getCause()).getStatusCode().value()).isEqualTo(409));
            assertThat(jdbc.queryForObject("SELECT body FROM mentor_memory_notes WHERE id=?", String.class, selected)).isEqualTo("after");
        } finally { executor.shutdownNow(); }
    }

    @Test
    void previewDisclosesDependentNotesAndUnknownLineageWithoutDeleting() {
        long owner = account("forget-dependencies");
        long conversation = conversation(owner);
        long turn = jdbc.queryForObject("INSERT INTO mentor_turns(conversation_id,request_id,student_message,status,attempt) VALUES (?,?,'private','INTERRUPTED',1) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID());
        long dependentNote = jdbc.queryForObject("INSERT INTO mentor_memory_notes(conversation_id,source_turn_id,category,body) VALUES (?,?,'NOTE','derived') RETURNING id", Long.class, conversation, turn);
        long derivedTurn = jdbc.queryForObject("INSERT INTO mentor_turns(conversation_id,request_id,student_message,status,attempt) VALUES (?,?,'derived','INTERRUPTED',1) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID());
        jdbc.update("INSERT INTO mentor_generation_contexts(conversation_id,turn_id,attempt,generation_epoch) VALUES (?,?,1,0)", conversation, derivedTurn);
        jdbc.update("INSERT INTO mentor_generation_sources(conversation_id,turn_id,attempt,source_type,source_id) VALUES (?,?,1,'TURN',?)", conversation, derivedTurn, Long.toString(turn));
        jdbc.update("INSERT INTO mentor_generation_contexts(conversation_id,turn_id,attempt,generation_epoch) VALUES (?,?,1,0)", conversation, turn);
        jdbc.update("INSERT INTO mentor_generation_sources(conversation_id,turn_id,attempt,source_type,source_id) VALUES (?,?,1,'TURN',?)", conversation, turn, Long.toString(derivedTurn));
        long downstreamNote = jdbc.queryForObject("INSERT INTO mentor_memory_notes(conversation_id,source_turn_id,category,body) VALUES (?,?,'NOTE','downstream') RETURNING id", Long.class, conversation, derivedTurn);
        var scope = new ForgetRequestService.Scope(List.of(), List.of(turn), List.of(), List.of());
        var proposal = service.propose(owner, "forget", scope);
        assertThat(proposal.dependencies()).extracting(ForgetRequestService.Dependency::type, ForgetRequestService.Dependency::id)
                .contains(org.assertj.core.groups.Tuple.tuple("note", dependentNote), org.assertj.core.groups.Tuple.tuple("turn", derivedTurn), org.assertj.core.groups.Tuple.tuple("note", downstreamNote));
        assertThat(proposal.incompleteProvenance()).isTrue();
        assertThatThrownBy(() -> service.confirm(owner, proposal.id(), scope, true))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_memory_notes WHERE id IN (?,?)", Integer.class, dependentNote, downstreamNote)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_turns WHERE id IN (?,?)", Integer.class, turn, derivedTurn)).isEqualTo(2);
        var expanded = new ForgetRequestService.Scope(List.of(dependentNote, downstreamNote), List.of(turn, derivedTurn), List.of(), List.of());
        var expandedProposal = service.propose(owner, "forget", expanded);
        service.confirm(owner, expandedProposal.id(), expanded, true);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_memory_notes WHERE id IN (?,?)", Integer.class, dependentNote, downstreamNote)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_turns WHERE id IN (?,?)", Integer.class, turn, derivedTurn)).isZero();
    }

    @Test
    void savedCitationRequiresItsOwnConsentEvenWhenGenerationLineageIsMissing() {
        long owner = account("forget-cached-citation"), conversation = conversation(owner);
        long origin = jdbc.queryForObject("""
                INSERT INTO mentor_turns(conversation_id,request_id,student_message,mentor_reply,status,attempt)
                VALUES (?,gen_random_uuid(),'syntheticviolet','received','COMPLETED',1) RETURNING id
                """, Long.class, conversation);
        long note = note(conversation, "syntheticviolet");
        long cached = jdbc.queryForObject("""
                INSERT INTO mentor_turns(conversation_id,request_id,student_message,mentor_reply,status,attempt,sources)
                VALUES (?,gen_random_uuid(),'a question','syntheticviolet','COMPLETED',1,?::jsonb) RETURNING id
                """, Long.class, conversation, json.writeValueAsString(List.of(
                    new MentorMemory.Source("S1", "原始留言", MentorPublicSources.messagePath(origin), "syntheticviolet"),
                    new MentorMemory.Source("S2", "学生手动保存 · 记忆 #"+note, null, "syntheticviolet"))));
        for (var selection : List.of(
                new ForgetRequestService.Scope(List.of(note), List.of(), List.of(), List.of()),
                new ForgetRequestService.Scope(List.of(), List.of(origin), List.of(), List.of()))) {
            var preview = service.propose(owner, "forget", selection);
            assertThat(preview.dependencies()).containsExactly(new ForgetRequestService.Dependency("turn", cached));
            assertThatThrownBy(() -> service.confirm(owner, preview.id(), selection, true))
                    .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
        }
    }

    @Test
    void changedCitationExcerptInvalidatesEarlierConsent() {
        long owner = account("forget-citation-change"), conversation = conversation(owner);
        long turn = jdbc.queryForObject("""
                INSERT INTO mentor_turns(conversation_id,request_id,student_message,mentor_reply,status,attempt)
                VALUES (?,gen_random_uuid(),'question','reply','COMPLETED',1) RETURNING id
                """, Long.class, conversation);
        var scope = new ForgetRequestService.Scope(List.of(), List.of(turn), List.of(), List.of());
        var preview = service.propose(owner, "forget", scope);
        jdbc.update("UPDATE mentor_turns SET sources=?::jsonb WHERE id=?", json.writeValueAsString(List.of(
                new MentorMemory.Source("S1", "new citation", null, "new fixture excerpt"))), turn);
        assertThatThrownBy(() -> service.confirm(owner, preview.id(), scope, true))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
    }

    @Test
    void previewDisclosesOtherFilesSharingOcrWithoutChangingEither() {
        long owner = account("forget-ocr");
        long conversation = conversation(owner);
        String sha = "a".repeat(64);
        long selected = jdbc.queryForObject("INSERT INTO mentor_files(conversation_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes) VALUES (?,?,'one.pdf','application/pdf',?,'',decode('01','hex')) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID(), sha);
        long shared = jdbc.queryForObject("INSERT INTO mentor_files(conversation_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes) VALUES (?,?,'two.pdf','application/pdf',?,'',decode('01','hex')) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID(), sha);
        long other = account("forget-ocr-other"), otherConversation = conversation(other);
        long otherFile = jdbc.queryForObject("INSERT INTO mentor_files(conversation_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes) VALUES (?,?,'other.pdf','application/pdf',?,'',decode('01','hex')) RETURNING id", Long.class, otherConversation, java.util.UUID.randomUUID(), sha);
        var upload = java.util.UUID.randomUUID();
        var otherUpload = java.util.UUID.randomUUID();
        jdbc.update("INSERT INTO resume_uploads(account_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes) VALUES (?,?,'other.pdf','application/pdf',?,'',decode('01','hex'))", other, otherUpload, sha);
        jdbc.update("INSERT INTO resume_uploads(account_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes) VALUES (?,?,'unlinked.pdf','application/pdf',?,'',decode('01','hex'))", owner, upload, sha);
        long derived = jdbc.queryForObject("INSERT INTO mentor_turns(conversation_id,request_id,student_message,status,attempt) VALUES (?,?,'derived','INTERRUPTED',1) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID());
        jdbc.update("INSERT INTO mentor_generation_contexts(conversation_id,turn_id,attempt,generation_epoch) VALUES (?,?,1,0)", conversation, derived);
        jdbc.update("INSERT INTO mentor_generation_sources(conversation_id,turn_id,attempt,source_type,source_id) VALUES (?,?,1,'FILE',?)", conversation, derived, Long.toString(shared));
        long note = jdbc.queryForObject("INSERT INTO mentor_memory_notes(conversation_id,source_turn_id,category,body) VALUES (?,?,'NOTE','derived') RETURNING id", Long.class, conversation, derived);
        var proposal = service.propose(owner, "forget", new ForgetRequestService.Scope(List.of(), List.of(), List.of(selected), List.of()));
        assertThat(proposal.sharedSources()).contains(new ForgetRequestService.SharedSource("file", Long.toString(shared)), new ForgetRequestService.SharedSource("resume_upload", upload.toString())).doesNotContain(new ForgetRequestService.SharedSource("file", Long.toString(otherFile)), new ForgetRequestService.SharedSource("resume_upload", otherUpload.toString()));
        assertThat(proposal.sharedDependencies()).contains(new ForgetRequestService.Dependency("turn", derived), new ForgetRequestService.Dependency("note", note));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_files WHERE id IN (?,?)", Integer.class, selected, shared)).isEqualTo(2);
    }

    @Test
    void proposalUsesOneRepeatableReadSnapshot() throws Exception {
        var transaction = ForgetRequestService.class.getDeclaredMethod("propose", long.class, String.class, ForgetRequestService.Scope.class)
                .getAnnotation(Transactional.class);
        assertThat(transaction.isolation()).isEqualTo(org.springframework.transaction.annotation.Isolation.REPEATABLE_READ);
        assertThat(transaction.propagation()).isEqualTo(org.springframework.transaction.annotation.Propagation.REQUIRES_NEW);
    }

    @Test
    void previewExcludesDependenciesCommittedAfterItsSnapshot() throws Exception {
        long owner = account("forget-snapshot"), conversation = conversation(owner);
        long turn = jdbc.queryForObject("INSERT INTO mentor_turns(conversation_id,request_id,student_message,status,attempt) VALUES (?,?,'source','INTERRUPTED',1) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID());
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (var blocker = java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
            blocker.setAutoCommit(false);
            try (var lock = blocker.prepareStatement("SELECT id FROM mentor_turns WHERE id=? FOR UPDATE")) {
                lock.setLong(1, turn); lock.executeQuery().close();
            }
            var future = executor.submit(() -> service.propose(owner, "forget", new ForgetRequestService.Scope(List.of(), List.of(turn), List.of(), List.of())));
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type='Lock' AND query LIKE '%FOR SHARE OF t%'", Integer.class) == 0 && System.nanoTime() < deadline) Thread.sleep(10);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type='Lock' AND query LIKE '%FOR SHARE OF t%'", Integer.class)).isPositive();
            try (var insert = blocker.prepareStatement("INSERT INTO mentor_memory_notes(conversation_id,source_turn_id,category,body) VALUES (?,?,'NOTE','late')")) {
                insert.setLong(1, conversation); insert.setLong(2, turn); insert.executeUpdate();
            }
            blocker.commit();
            assertThat(future.get(5, java.util.concurrent.TimeUnit.SECONDS).dependencies()).isEmpty();
        } finally { executor.shutdownNow(); }
    }

    @Test
    void resumePreviewFindsDirectAndSharedFileDependencies() {
        long owner = account("forget-resume-cross-type"), conversation = conversation(owner);
        String hash = "b".repeat(64);
        var upload = java.util.UUID.randomUUID();
        jdbc.update("INSERT INTO resume_uploads(account_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes) VALUES (?,?,'resume.pdf','application/pdf',?,'',decode('01','hex'))", owner, upload, hash);
        jdbc.update("INSERT INTO resume_versions(account_id,version,upload_request_id) VALUES (?,2,?)", owner, upload);
        long file = jdbc.queryForObject("INSERT INTO mentor_files(conversation_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes) VALUES (?,?,'same.pdf','application/pdf',?,'',decode('01','hex')) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID(), hash);
        long direct = jdbc.queryForObject("INSERT INTO mentor_turns(conversation_id,request_id,student_message,status,attempt) VALUES (?,?,'resume derived','INTERRUPTED',1) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID());
        long shared = jdbc.queryForObject("INSERT INTO mentor_turns(conversation_id,request_id,student_message,status,attempt) VALUES (?,?,'file derived','INTERRUPTED',1) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID());
        for (long turn : List.of(direct, shared)) jdbc.update("INSERT INTO mentor_generation_contexts(conversation_id,turn_id,attempt,generation_epoch) VALUES (?,?,1,0)", conversation, turn);
        jdbc.update("INSERT INTO mentor_generation_sources(conversation_id,turn_id,attempt,source_type,source_id) VALUES (?,?,1,'RESUME','2')", conversation, direct);
        jdbc.update("INSERT INTO mentor_generation_sources(conversation_id,turn_id,attempt,source_type,source_id) VALUES (?,?,1,'FILE',?)", conversation, shared, Long.toString(file));
        var proposal = service.propose(owner, "forget", new ForgetRequestService.Scope(List.of(), List.of(), List.of(), List.of(2L)));
        assertThat(proposal.dependencies()).contains(new ForgetRequestService.Dependency("turn", direct));
        assertThat(proposal.sharedSources()).contains(new ForgetRequestService.SharedSource("file", Long.toString(file)), new ForgetRequestService.SharedSource("resume_upload", upload.toString()));
        assertThat(proposal.sharedDependencies()).contains(new ForgetRequestService.Dependency("turn", shared));
    }

    @Test
    void firstResumePreviewReportsOnlyActualDependencies() {
        long owner = account("forget-first-resume"), conversation = conversation(owner);
        long turn = jdbc.queryForObject("INSERT INTO mentor_turns(conversation_id,request_id,student_message,status,attempt) VALUES (?,?,'retained','INTERRUPTED',1) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID());
        long retainedNote = note(conversation, "retained note");
        long file = jdbc.queryForObject("INSERT INTO mentor_files(conversation_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes) VALUES (?,?,'retained.pdf','application/pdf',?,'',decode('01','hex')) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID(), "a".repeat(64));
        long sideChat = jdbc.queryForObject("INSERT INTO mentor_side_chats(conversation_id,title) VALUES (?,'retained') RETURNING id", Long.class, conversation);
        long assessment = jdbc.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt) VALUES (?,1,'design',?,'FAILED',1) RETURNING id", Long.class, owner, "b".repeat(64));
        jdbc.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?)", owner, assessment);
        jdbc.update("INSERT INTO career_skill_sessions(assessment_id,account_id,conversation_id,side_chat_id,state) VALUES (?,?,?,?,'{}')", assessment, owner, conversation, sideChat);
        jdbc.update("INSERT INTO learning_topic_chats(conversation_id,capability_id,side_chat_id) VALUES (?,'sql',?)", conversation, sideChat);
        var proposalId = java.util.UUID.randomUUID();
        jdbc.update("INSERT INTO direction_change_proposals(id,account_id,old_assessment_id,direction_id) VALUES (?,?,?,'java-backend')", proposalId, owner, assessment);
        long evidence = jdbc.queryForObject("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','SELF_REPORT','fixture','PENDING') RETURNING id", Long.class, owner);
        var evidenceRequest = java.util.UUID.randomUUID();
        jdbc.update("INSERT INTO resume_evidence_updates(account_id,request_id,evidence_id,version) VALUES (?,?,?,1)", owner, evidenceRequest, evidence);
        var interviewChat = jdbc.queryForObject("INSERT INTO mentor_side_chats(conversation_id,title) VALUES (?,'interview') RETURNING id", Long.class, conversation);
        var session = java.util.UUID.randomUUID();
        jdbc.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'INTERVIEW','PHONE','ACTIVE')", session, owner, session.toString());
        jdbc.update("INSERT INTO interview_reports(session_id,account_id,request_id,report) VALUES (?,?,?,'{}')", session, owner, session.toString());
        jdbc.update("INSERT INTO interview_topic_chats(session_id,topic_index,side_chat_id) VALUES (?,0,?)", session, interviewChat);
        jdbc.update("INSERT INTO mentor_document_ocr(account_id,sha256,status,attempt,available_at) VALUES (?,?,'PROCESSING',1,now())", owner, "a".repeat(64));
        var proposal = service.propose(owner, "forget", new ForgetRequestService.Scope(List.of(), List.of(), List.of(), List.of(1L)));
        assertThat(proposal.dependencies()).contains(
                new ForgetRequestService.Dependency("career_assessment", assessment),
                new ForgetRequestService.Dependency("career_target", owner));
        assertThat(proposal.references()).contains(
                new ForgetRequestService.Reference("career_skill_session", "[" + assessment + "]", "cascade"),
                new ForgetRequestService.Reference("direction_change_proposal", "[\"" + proposalId + "\"]", "cascade"),
                new ForgetRequestService.Reference("resume_evidence_update", "[" + owner + ", \"" + evidenceRequest + "\"]", "restrict"));
        assertThat(proposal.dependencies()).doesNotContain(
                new ForgetRequestService.Dependency("conversation", conversation),
                new ForgetRequestService.Dependency("turn", turn),
                new ForgetRequestService.Dependency("note", retainedNote),
                new ForgetRequestService.Dependency("file", file),
                new ForgetRequestService.Dependency("side_chat", sideChat));
        assertThat(proposal.references()).noneMatch(r -> r.type().equals("learning_topic_chat") || r.type().equals("interview_topic_chat"));
    }

    @Test
    void deletingFirstResumePreservesConversationAndItsUnselectedContents() {
        long owner = account("forget-preserve-conversation"), conversation = conversation(owner);
        long retainedNote = note(conversation, "retained");
        long turn = jdbc.queryForObject("INSERT INTO mentor_turns(conversation_id,request_id,student_message,status,attempt) VALUES (?,?,'retained','INTERRUPTED',1) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID());
        long file = jdbc.queryForObject("INSERT INTO mentor_files(conversation_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes) VALUES (?,?,'retained.pdf','application/pdf',?,'',decode('01','hex')) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID(), "a".repeat(64));
        long sideChat = jdbc.queryForObject("INSERT INTO mentor_side_chats(conversation_id,title) VALUES (?,'retained') RETURNING id", Long.class, conversation);
        jdbc.update("INSERT INTO learning_topic_chats(conversation_id,capability_id,side_chat_id) VALUES (?,'sql',?)", conversation, sideChat);
        jdbc.update("DELETE FROM resume_versions WHERE account_id=? AND version=1", owner);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_main_conversations WHERE id=? AND first_resume_version IS NULL", Integer.class, conversation)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_memory_notes WHERE id=?", Integer.class, retainedNote)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_turns WHERE id=?", Integer.class, turn)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_files WHERE id=?", Integer.class, file)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM learning_topic_chats WHERE side_chat_id=?", Integer.class, sideChat)).isEqualTo(1);
    }

    @org.springframework.beans.factory.annotation.Autowired WorkspaceController workspaceController;
    @org.springframework.beans.factory.annotation.Autowired CareerPlans careerPlans;

    @Test
    void workspaceStillExposesConversationAfterLastResumeIsDeleted() {
        long owner = account("forget-workspace"), conversation = conversation(owner);
        jdbc.update("DELETE FROM resume_versions WHERE account_id=?", owner);
        var principal = org.mockito.Mockito.mock(com.fieldward.account.AccountPrincipal.class);
        org.mockito.Mockito.when(principal.accountId()).thenReturn(owner);
        var state = workspaceController.workspace(principal);
        assertThat(state.workspace()).isNotNull();
        assertThat(state.workspace().conversationId()).isEqualTo(Long.toString(conversation));
        assertThat(state.workspace().latestResumeVersion()).isNull();
        assertThat(careerPlans.state(owner).resumeVersion()).isNull();
    }

    @Test
    void skillSessionRejectsAnotherAccountsConversation() {
        long owner = account("forget-cross-skill-owner"), other = account("forget-cross-skill-other");
        conversation(owner);
        long otherConversation = conversation(other);
        jdbc.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,2,2,'{}')", owner);
        long assessment = jdbc.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt) VALUES (?,2,'design',?,'FAILED',1) RETURNING id", Long.class, owner, "b".repeat(64));
        long sideChat = jdbc.queryForObject("INSERT INTO mentor_side_chats(conversation_id,title) VALUES (?,'cross-account fixture') RETURNING id", Long.class, otherConversation);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO career_skill_sessions(assessment_id,account_id,conversation_id,side_chat_id,state) VALUES (?,?,?,?,'{}')", assessment, owner, otherConversation, sideChat))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    @Test
    void migrationPreservesLegacyMismatchButRejectsNewMismatches() throws Exception {
        try (var connection = java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
            connection.setAutoCommit(false);
            try (var sql = connection.createStatement()) {
                sql.execute("CREATE SCHEMA skill_owner_migration_test");
                sql.execute("SET LOCAL search_path TO skill_owner_migration_test");
                sql.execute("CREATE TABLE mentor_main_conversations (id bigint PRIMARY KEY, account_id bigint NOT NULL, first_resume_version bigint NOT NULL)");
                sql.execute("CREATE TABLE career_skill_sessions (account_id bigint NOT NULL, conversation_id bigint NOT NULL, assessment_id bigint NOT NULL)");
                sql.execute("CREATE TABLE career_assessments (id bigint PRIMARY KEY, account_id bigint NOT NULL, resume_version bigint NOT NULL)");
                sql.execute("INSERT INTO mentor_main_conversations VALUES (10, 1, 1), (20, 2, 1)");
                sql.execute("INSERT INTO career_assessments VALUES (100, 1, 2)");
                sql.execute("INSERT INTO career_skill_sessions VALUES (1, 20, 100)");
                try (var stream = java.util.Objects.requireNonNull(getClass().getResourceAsStream("/db/migration/V35__skill_session_account_integrity.sql"))) {
                    sql.execute(new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                }
                try (var rows = sql.executeQuery("SELECT count(*) FROM career_skill_sessions WHERE account_id=1 AND conversation_id=20")) {
                    rows.next();
                    assertThat(rows.getInt(1)).isEqualTo(1);
                }
                try (var check = connection.prepareStatement(ForgetRequestService.CROSS_ACCOUNT_SKILL_DEPENDENCY)) {
                    for (long[] input : new long[][] {{1, 2, 1}, {2, 1, 0}, {1, 1, 0}, {2, 2, 0}}) {
                        check.setLong(1, input[0]); check.setLong(2, input[1]);
                        try (var rows = check.executeQuery()) {
                            rows.next();
                            assertThat(rows.getBoolean(1)).isEqualTo(input[2] == 1);
                        }
                    }
                }
                sql.execute("INSERT INTO career_skill_sessions VALUES (1, 10, 100)");
                var savepoint = connection.setSavepoint();
                assertThatThrownBy(() -> sql.execute("INSERT INTO career_skill_sessions VALUES (1, 20, 100)"))
                        .isInstanceOf(java.sql.SQLException.class);
                connection.rollback(savepoint);
            } finally {
                connection.rollback();
            }
        }
    }

    @Test
    void previewRejectsOversizedDependencyGraphs() {
        long owner = account("forget-graph-limit"), conversation = conversation(owner);
        long turn = jdbc.queryForObject("INSERT INTO mentor_turns(conversation_id,request_id,student_message,status,attempt) VALUES (?,?,'source','INTERRUPTED',1) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID());
        jdbc.update("INSERT INTO mentor_memory_notes(conversation_id,source_turn_id,category,body) SELECT ?,?,'NOTE','n' || i FROM generate_series(1,501) i", conversation, turn);
        assertThatThrownBy(() -> service.propose(owner, "forget", new ForgetRequestService.Scope(List.of(), List.of(turn), List.of(), List.of())))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(422));
    }

    @Test
    void confirmationRequiresConsentAndRejectsChangedPreview() {
        long owner = account("forget-revalidate"), conversation = conversation(owner);
        long turn = jdbc.queryForObject("INSERT INTO mentor_turns(conversation_id,request_id,student_message,status,attempt) VALUES (?,?,'source','INTERRUPTED',1) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID());
        var scope = new ForgetRequestService.Scope(List.of(), List.of(turn), List.of(), List.of());
        var proposal = service.propose(owner, "forget", scope);
        assertThatThrownBy(() -> service.confirm(owner, proposal.id(), scope, false))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(400));
        jdbc.update("INSERT INTO mentor_memory_notes(conversation_id,source_turn_id,category,body) VALUES (?,?,'NOTE','new dependency')", conversation, turn);
        assertThatThrownBy(() -> service.confirm(owner, proposal.id(), scope, true))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_turns WHERE id=?", Integer.class, turn)).isEqualTo(1);
    }

    @Test
    void confirmationRejectsChangedSelectedContent() {
        long owner = account("forget-content"), conversation = conversation(owner);
        long selected = note(conversation, "original");
        var scope = new ForgetRequestService.Scope(List.of(selected), List.of(), List.of(), List.of());
        var proposal = service.propose(owner, "forget", scope);
        jdbc.update("UPDATE mentor_memory_notes SET body='changed' WHERE id=?", selected);
        assertThatThrownBy(() -> service.confirm(owner, proposal.id(), scope, true))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
    }

    @Test
    void confirmationRejectsChangedSelectedFileContent() {
        long owner = account("forget-file-content"), conversation = conversation(owner);
        long file = jdbc.queryForObject("INSERT INTO mentor_files(conversation_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes) VALUES (?,?,'one.pdf','application/pdf',?,'original',decode('01','hex')) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID(), "d".repeat(64));
        var scope = new ForgetRequestService.Scope(List.of(), List.of(), List.of(file), List.of());
        var proposal = service.propose(owner, "forget", scope);
        jdbc.update("UPDATE mentor_files SET extracted_text='changed' WHERE id=?", file);
        assertThatThrownBy(() -> service.confirm(owner, proposal.id(), scope, true))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
    }

    @Test
    void confirmationRejectsOcrResultsChangedAfterPreview() {
        long owner = account("forget-ocr-content"), conversation = conversation(owner);
        String hash = "f".repeat(64);
        long file = jdbc.queryForObject("INSERT INTO mentor_files(conversation_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes) VALUES (?,?,'scan.pdf','application/pdf',?,'',decode('01','hex')) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID(), hash);
        jdbc.update("INSERT INTO mentor_document_ocr(account_id,sha256,status,attempt,available_at) VALUES (?,?,'PROCESSING',1,now())", owner, hash);
        var scope = new ForgetRequestService.Scope(List.of(), List.of(), List.of(file), List.of());
        var proposal = service.propose(owner, "forget", scope);
        jdbc.update("UPDATE mentor_document_ocr SET status='READY',body='private OCR text' WHERE account_id=? AND sha256=?", owner, hash);
        assertThatThrownBy(() -> service.confirm(owner, proposal.id(), scope, true))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
        var second = service.propose(owner, "forget", scope);
        jdbc.update("UPDATE mentor_document_ocr SET body='corrected OCR text' WHERE account_id=? AND sha256=?", owner, hash);
        assertThatThrownBy(() -> service.confirm(owner, second.id(), scope, true))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
    }

    @Test
    void confirmationRejectsNewSharedSourcesAndLegacyProposals() {
        long owner = account("forget-shared-revalidate"), conversation = conversation(owner);
        String sha = "c".repeat(64);
        long selected = jdbc.queryForObject("INSERT INTO mentor_files(conversation_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes) VALUES (?,?,'one.pdf','application/pdf',?,'',decode('01','hex')) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID(), sha);
        var scope = new ForgetRequestService.Scope(List.of(), List.of(), List.of(selected), List.of());
        var proposal = service.propose(owner, "forget", scope);
        jdbc.update("INSERT INTO mentor_files(conversation_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes) VALUES (?,?,'two.pdf','application/pdf',?,'',decode('01','hex'))", conversation, java.util.UUID.randomUUID(), sha);
        assertThatThrownBy(() -> service.confirm(owner, proposal.id(), scope, true))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
        jdbc.update("UPDATE mentor_forget_requests SET preview_fingerprint=NULL WHERE id=?::uuid", proposal.id());
        assertThatThrownBy(() -> service.confirm(owner, proposal.id(), scope, true))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
    }

    @Test
    void fingerprintsAreKeyedAndExpiredProposalsAreRejected() throws Exception {
        long owner = account("forget-expiry"), conversation = conversation(owner);
        long selected = note(conversation, "short private value");
        var scope = new ForgetRequestService.Scope(List.of(selected), List.of(), List.of(), List.of());
        var proposal = service.propose(owner, "forget", scope);
        String fingerprint = jdbc.queryForObject("SELECT preview_fingerprint FROM mentor_forget_requests WHERE id=?::uuid", String.class, proposal.id());
        assertThat(fingerprint).matches("[0-9a-f]{64}");
        var differentProcess = new ForgetRequestService(jdbc, json, credits);
        assertThatThrownBy(() -> new org.springframework.transaction.support.TransactionTemplate(transactions).execute(status -> differentProcess.confirm(owner, proposal.id(), scope, true)))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
        jdbc.update("UPDATE mentor_forget_requests SET created_at=now()-interval '25 hours' WHERE id=?::uuid", proposal.id());
        assertThatThrownBy(() -> service.confirm(owner, proposal.id(), scope, true))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(404));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_forget_requests WHERE id=?::uuid", Integer.class, proposal.id())).isEqualTo(1);
    }

    @Test
    void endpointsRemainUnavailableAndDoNotStoreDescriptions() {
        long owner = account("forget-disabled");
        var principal = org.mockito.Mockito.mock(com.fieldward.account.AccountPrincipal.class);
        org.mockito.Mockito.when(principal.accountId()).thenReturn(owner);
        assertThatThrownBy(() -> controller.proposeForget(principal, new MentorLibraryController.ForgetInput("private fact")))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(503));
        var scope = new ForgetRequestService.Scope(List.of(1L), List.of(), List.of(), List.of());
        assertThatThrownBy(() -> controller.confirmForget(principal, java.util.UUID.randomUUID().toString(), new MentorLibraryController.ForgetConfirmation(true, scope)))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(503));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_forget_requests WHERE account_id=?", Integer.class, owner)).isZero();
    }
    @Test
    void fileConfirmationRejectsSharedSources() {
        long owner = account("forget-file-confirm"), conversation = conversation(owner);
        String hash = "b".repeat(64);
        long first = jdbc.queryForObject("INSERT INTO mentor_files(conversation_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes) VALUES (?,?,'one.pdf','application/pdf',?,'',decode('01','hex')) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID(), hash);
        long second = jdbc.queryForObject("INSERT INTO mentor_files(conversation_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes) VALUES (?,?,'two.pdf','application/pdf',?,'',decode('01','hex')) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID(), hash);
        jdbc.update("INSERT INTO mentor_document_ocr(account_id,sha256,status,attempt,available_at,body) VALUES (?,?,'READY',1,now(),'private')", owner, hash);
        var scope = new ForgetRequestService.Scope(List.of(), List.of(), List.of(first), List.of());
        var preview = service.propose(owner, "forget", scope);
        assertThatThrownBy(() -> service.confirm(owner, preview.id(), scope, true))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_files WHERE id=?", Integer.class, first)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_files WHERE id=?", Integer.class, second)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_document_ocr WHERE account_id=? AND sha256=?", Integer.class, owner, hash)).isEqualTo(1);
    }

    @Test
    void resumeConfirmationProtectsOriginalUpload() {
        long owner = account("forget-resume-confirm"), conversation = conversation(owner);
        String hash = "c".repeat(64);
        var upload = java.util.UUID.randomUUID();
        jdbc.update("INSERT INTO resume_uploads(account_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes) VALUES (?,?,'original.pdf','application/pdf',?,'',decode('01','hex'))", owner, upload, hash);
        jdbc.update("INSERT INTO resume_versions(account_id,version,upload_request_id) VALUES (?,2,?)", owner, upload);
        jdbc.update("INSERT INTO mentor_document_ocr(account_id,sha256,status,attempt,available_at,body) VALUES (?,?,'READY',1,now(),'private')", owner, hash);
        var scope = new ForgetRequestService.Scope(List.of(), List.of(), List.of(), List.of(2L));
        var preview = service.propose(owner, "forget", scope);
        assertThatThrownBy(() -> service.confirm(owner, preview.id(), scope, true))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM resume_versions WHERE account_id=? AND version=2", Integer.class, owner)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM resume_uploads WHERE account_id=? AND request_id=?", Integer.class, owner, upload)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_document_ocr WHERE account_id=? AND sha256=?", Integer.class, owner, hash)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT resume_version_high_water FROM accounts WHERE id=?", Long.class, owner)).isEqualTo(2);
    }

    @Test
    void mainChatConfirmsOnlyTheChosenOwnersAttachmentAndItsSearchAndOcr() {
        long owner = account("ordinary-forget-file"), other = account("ordinary-forget-control");
        long conversation = conversation(owner), control = conversation(other);
        String hash = "3".repeat(64);
        String fileSql = """
                INSERT INTO mentor_files(conversation_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes)
                VALUES (?,gen_random_uuid(),'会议记录.pdf','application/pdf',?,'',decode('01','hex')) RETURNING id
                """;
        long file = jdbc.queryForObject(fileSql, Long.class, conversation, hash);
        long otherFile = jdbc.queryForObject(fileSql, Long.class, control, hash);
        for (long account : List.of(owner, other)) jdbc.update("""
                INSERT INTO mentor_document_ocr(account_id,sha256,status,attempt,available_at,body)
                VALUES (?,?,'READY',1,now(),'orchidmeeting')
                """, account, hash);
        String select = "预览遗忘 附件 #" + file;
        assertThat(chat.matches(select)).isTrue();
        var preview = chat.handle(owner, null, select);
        assertThat(preview.text()).contains("会议记录.pdf", "OCR");
        assertThatThrownBy(() -> chat.handle(other, null, select)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> chat.handle(other, null, "确认遗忘 " + preview.forgetProposal())).isInstanceOf(ResponseStatusException.class);
        chat.handle(owner, null, "取消遗忘 " + preview.forgetProposal());
        assertThatThrownBy(() -> chat.handle(owner, null, "确认遗忘 " + preview.forgetProposal())).isInstanceOf(ResponseStatusException.class);
        var renewed = chat.handle(owner, null, select);
        assertThat(chat.handle(owner, null, "确认遗忘 " + renewed.forgetProposal()).historyChanged()).isTrue();
        assertThatThrownBy(() -> chat.handle(owner, null, "确认遗忘 " + renewed.forgetProposal())).isInstanceOf(ResponseStatusException.class);
        assertThat(jdbc.queryForList("SELECT id FROM mentor_files WHERE id IN (?,?)", Long.class, file, otherFile)).containsExactly(otherFile);
        assertThat(jdbc.queryForList("SELECT account_id FROM mentor_document_ocr WHERE sha256=? AND mentor_search_vector(body) @@ to_tsquery('simple','orchidmeeting')", Long.class, hash)).containsExactly(other);
    }

    @Test
    void mainChatCanPreviewMemoriesFromOneMessageWithoutListingTheirPrivateText() {
        long owner = account("ordinary-forget-memory"), conversation = conversation(owner);
        long turn = jdbc.queryForObject("INSERT INTO mentor_turns(conversation_id,request_id,student_message,status,attempt) VALUES (?,gen_random_uuid(),'原始留言','INTERRUPTED',1) RETURNING id", Long.class, conversation);
        jdbc.update("INSERT INTO mentor_memory_notes(conversation_id,source_turn_id,category,body) VALUES (?,?,'NOTE','internal-note-body')", conversation, turn);
        var preview = chat.handle(owner, null, "预览遗忘 本轮记忆 #" + turn);
        assertThat(preview.text()).contains("长期记忆").doesNotContain("internal-note-body");
        assertThat(chat.handle(owner, null, "确认遗忘 " + preview.forgetProposal()).historyChanged()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_turns WHERE id=?", Integer.class, turn)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_memory_notes WHERE source_turn_id=?", Integer.class, turn)).isZero();
    }

    @Test
    void changingTheNotesBoundToTheSelectedMessageRequiresANewPreview() {
        long owner = account("ordinary-forget-memory-change"), conversation = conversation(owner);
        long turn = jdbc.queryForObject("INSERT INTO mentor_turns(conversation_id,request_id,student_message,status,attempt) VALUES (?,gen_random_uuid(),'自述','INTERRUPTED',1) RETURNING id", Long.class, conversation);
        String insert = "INSERT INTO mentor_memory_notes(conversation_id,source_turn_id,category,body) VALUES (?,?,'NOTE',?)";
        jdbc.update(insert, conversation, turn, "第一条");
        var preview = chat.handle(owner, null, "预览遗忘 本轮记忆 #" + turn);
        jdbc.update(insert, conversation, turn, "新增一条");
        assertThatThrownBy(() -> chat.handle(owner, null, "确认遗忘 " + preview.forgetProposal()))
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode().value()).isEqualTo(409));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_memory_notes WHERE source_turn_id=?", Integer.class, turn)).isEqualTo(2);
    }

    @Test
    void mainChatCanForgetAnArchivedVersionAndProtectsEditedDraftCopies() {
        long owner = account("ordinary-forget-resume");
        conversation(owner);
        jdbc.update("""
                INSERT INTO resume_versions(account_id,version,draft_revision,content)
                VALUES (?,2,2,'{"profile":{"name":"Aster"},"education":{"school":"Synthetic Academy"}}'),(?,3,3,'{}')
                """, owner, owner);
        var preview = chat.handle(owner, null, "预览遗忘 简历 #2");
        assertThat(preview.forgetProposal()).isNotNull();
        jdbc.update("""
                INSERT INTO resume_drafts(account_id,revision,content)
                VALUES (?,3,'{"profile":{"name":"Aster"},"skills":["SQL"],"layout":{"theme":"RULED"}}')
                """, owner);
        assertThatThrownBy(() -> chat.handle(owner, null, "确认遗忘 " + preview.forgetProposal())).isInstanceOf(ResponseStatusException.class);
        assertThat(chat.handle(owner, null, "预览遗忘 简历 #2").forgetProposal()).isNull();
        jdbc.update("UPDATE resume_drafts SET content='{}', revision=4 WHERE account_id=?", owner);
        var next = chat.handle(owner, null, "预览遗忘 简历 #2");
        assertThat(chat.handle(owner, null, "确认遗忘 " + next.forgetProposal()).historyChanged()).isTrue();
        assertThat(jdbc.queryForList("SELECT version FROM resume_versions WHERE account_id=? ORDER BY version", Long.class, owner)).containsExactly(1L,3L);
    }

    private java.util.UUID archivedUpload(long owner, String hash) {
        conversation(owner);
        var id = java.util.UUID.randomUUID();
        jdbc.update("""
                INSERT INTO resume_uploads(account_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes)
                VALUES (?,?,'历史作品集.pdf','application/pdf',?,'',decode('01','hex'))
                """, owner, id, hash);
        jdbc.update("INSERT INTO resume_versions(account_id,version,upload_request_id) VALUES (?,2,?)", owner, id);
        jdbc.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,3,3,'{}')", owner);
        jdbc.update("INSERT INTO mentor_document_ocr(account_id,sha256,status,attempt,available_at,body) VALUES (?,?,'READY',1,now(),'private project summary')", owner, hash);
        return id;
    }

    @Test void chatClearsOneHistoricalUploadAndItsOcrOnlyAfterMatchingConfirmation() {
        long owner = account("archived-upload-selected"), other = account("archived-upload-control");
        String hash = "e".repeat(64);
        var id = archivedUpload(owner, hash);
        var otherId = archivedUpload(other, hash);
        var preview = chat.handle(owner, null, "预览遗忘 简历 #2");
        assertThat(preview.text()).contains("简历版本 #2", "历史作品集.pdf", "上传原件", "提取正文", "OCR")
                .doesNotContain("private project summary");
        assertThat(preview.forgetProposal()).isNotNull();
        String confirm = "确认遗忘 " + preview.forgetProposal();
        assertThatThrownBy(() -> chat.handle(other, null, confirm)).isInstanceOf(ResponseStatusException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM resume_uploads WHERE account_id=? AND request_id=?", Integer.class, owner, id)).isOne();
        assertThat(chat.handle(owner, null, confirm).historyChanged()).isTrue();
        assertThat(jdbc.queryForList("SELECT version FROM resume_versions WHERE account_id=? ORDER BY version", Long.class, owner))
                .containsExactly(1L, 3L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM resume_uploads WHERE account_id=? AND request_id=?", Integer.class, owner, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_document_ocr WHERE account_id=? AND sha256=?", Integer.class, owner, hash)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM resume_uploads WHERE account_id=? AND request_id=?", Integer.class, other, otherId)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_document_ocr WHERE account_id=? AND sha256=?", Integer.class, other, hash)).isOne();
        assertThatThrownBy(() -> chat.handle(owner, null, confirm)).isInstanceOf(ResponseStatusException.class);
    }

    @Test void changedUploadOrConvertedCopyKeepsTheOriginalAfterPreview() {
        long owner = account("archived-upload-change");
        var id = archivedUpload(owner, "f".repeat(64));
        var preview = chat.handle(owner, null, "预览遗忘 简历 #2");
        assertThat(preview.forgetProposal()).isNotNull();
        jdbc.update("UPDATE resume_uploads SET file_bytes=decode('02','hex') WHERE account_id=? AND request_id=?", owner, id);
        assertThatThrownBy(() -> chat.handle(owner, null, "确认遗忘 " + preview.forgetProposal()))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
        var fresh = chat.handle(owner, null, "预览遗忘 简历 #2");
        assertThat(fresh.forgetProposal()).isNotNull();
        jdbc.update("""
                INSERT INTO resume_versions(account_id,version,content,draft_revision) VALUES (?,4,
                '{"experiences":[{"title":"原件正文（请核对并整理）","contribution":"private project summary"}]}',4)
                """, owner);
        assertThatThrownBy(() -> chat.handle(owner, null, "确认遗忘 " + fresh.forgetProposal()))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
        assertThat(chat.handle(owner, null, "预览遗忘 简历 #2").forgetProposal()).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM resume_versions WHERE account_id=? AND version=2", Integer.class, owner)).isOne();
    }

    @Test void newAttachmentSharingHistoricalUploadInvalidatesConfirmation() {
        long owner = account("archived-upload-shared-after-preview");
        String hash = "c".repeat(64);
        archivedUpload(owner, hash);
        var preview = chat.handle(owner, null, "预览遗忘 简历 #2");
        assertThat(preview.forgetProposal()).isNotNull();
        jdbc.update("""
                INSERT INTO mentor_files(conversation_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes)
                SELECT id,gen_random_uuid(),'副本.pdf','application/pdf',?,'',decode('01','hex')
                FROM mentor_main_conversations WHERE account_id=?
                """, hash, owner);
        assertThatThrownBy(() -> chat.handle(owner, null, "确认遗忘 " + preview.forgetProposal()))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
        var blocked = chat.handle(owner, null, "预览遗忘 简历 #2");
        assertThat(blocked.forgetProposal()).isNull();
        assertThat(blocked.text()).contains("相同来源");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM resume_uploads WHERE account_id=?", Integer.class, owner)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_document_ocr WHERE account_id=?", Integer.class, owner)).isOne();
    }

    private long note(long conversation, String body) { return jdbc.queryForObject("INSERT INTO mentor_memory_notes(conversation_id,category,body) VALUES (?, 'NOTE', ?) RETURNING id", Long.class, conversation, body); }
    private long account(String name) { return jdbc.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,'fixture','STUDENT') RETURNING id", Long.class, name+"@test.invalid", name); }
    private long conversation(long account) {
        jdbc.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}'::jsonb)", account);
        return jdbc.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1) RETURNING id", Long.class, account);
    }
}
