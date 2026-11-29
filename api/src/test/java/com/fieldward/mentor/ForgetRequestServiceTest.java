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
    @Autowired ForgetRequestService service;
    @Autowired MentorLibraryController controller;

    @Test @Transactional
    void previewIsBoundToExplicitOwnedObjectsAndConfirmRemainsUnavailable() {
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
        assertThatThrownBy(() -> service.confirm(other, proposal.id(), scope)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.confirm(owner, proposal.id(), new ForgetRequestService.Scope(List.of(retained), List.of(), List.of(), List.of()))).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.confirm(owner, proposal.id(), scope)).isInstanceOf(ResponseStatusException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_memory_notes WHERE id IN (?,?)", Integer.class, selected, retained)).isEqualTo(2);
    }

    @Test @Transactional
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
        assertThatThrownBy(() -> service.confirm(owner, proposal.id(), scope)).isInstanceOf(ResponseStatusException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mentor_memory_notes WHERE id=?", Integer.class, dependentNote)).isEqualTo(1);
    }

    @Test @Transactional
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

    @Test @Transactional
    void previewRejectsOversizedDependencyGraphs() {
        long owner = account("forget-graph-limit"), conversation = conversation(owner);
        long turn = jdbc.queryForObject("INSERT INTO mentor_turns(conversation_id,request_id,student_message,status,attempt) VALUES (?,?,'source','INTERRUPTED',1) RETURNING id", Long.class, conversation, java.util.UUID.randomUUID());
        jdbc.update("INSERT INTO mentor_memory_notes(conversation_id,source_turn_id,category,body) SELECT ?,?,'NOTE','n' || i FROM generate_series(1,501) i", conversation, turn);
        assertThatThrownBy(() -> service.propose(owner, "forget", new ForgetRequestService.Scope(List.of(), List.of(turn), List.of(), List.of())))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(422));
    }

    @Test @Transactional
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
    private long note(long conversation, String body) { return jdbc.queryForObject("INSERT INTO mentor_memory_notes(conversation_id,category,body) VALUES (?, 'NOTE', ?) RETURNING id", Long.class, conversation, body); }
    private long account(String name) { return jdbc.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,'fixture','STUDENT') RETURNING id", Long.class, name+"@test.invalid", name); }
    private long conversation(long account) {
        jdbc.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}'::jsonb)", account);
        return jdbc.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1) RETURNING id", Long.class, account);
    }
}
