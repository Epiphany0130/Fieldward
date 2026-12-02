package com.fieldward.mentor;

import com.fieldward.credits.CreditService;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Registered exclusively by LocalForgetSandbox after seeding its new embedded database. */
class SandboxForgetRequestService extends ForgetRequestService {
    private final JdbcTemplate db;
    private final LocalForgetSandbox.Fixture fixture;

    SandboxForgetRequestService(JdbcTemplate db, JsonMapper json, CreditService credits, LocalForgetSandbox.Fixture fixture) {
        super(db, json, credits);
        this.db = db;
        this.fixture = fixture;
    }

    @Override
    void clearOriginals(long owner, Scope scope, PreviewSnapshot preview) {
        if (owner != fixture.owner() || !scope.equals(fixture.grant().scope()))
            throw conflict("演示只允许清理启动时创建的样本");
        if (!preview.dependencies().isEmpty() || !preview.sharedSources().isEmpty()
                || !preview.references().isEmpty() || !preview.sharedDependencies().isEmpty())
            throw conflict("原件仍有关联记录或共享来源");
        // Even a new writer without an application barrier must not race the final check.
        // These fail-fast table locks run only in this disposable, standalone database.
        try {
            db.execute("""
                    LOCK TABLE mentor_files, resume_uploads, resume_versions, resume_drafts, mentor_document_ocr, mentor_turns,
                    mentor_memory_notes, mentor_generation_sources, career_assessments, resume_evidence_updates,
                    interview_session_context, personal_job_analyses, personal_analysis_legacy_allowances
                    IN SHARE ROW EXCLUSIVE MODE NOWAIT
                    """);
        } catch (CannotAcquireLockException busy) {
            throw conflict("资料正在使用，请重新预览");
        }
        if (!preview.equals(snapshot(owner, scope))) throw conflict("预览已变更，请重新预览");
        // The fixture's unique marker also catches restored or reformatted editable copies.
        boolean hasCopy = Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM resume_versions WHERE account_id=? AND version<>2
                        AND strpos(lower(content::text),'violetfixtureresume')>0
                    UNION ALL
                    SELECT 1 FROM resume_drafts WHERE account_id=?
                        AND strpos(lower(content::text),'violetfixtureresume')>0
                )
                """, Boolean.class, owner, owner));
        if (hasCopy) throw conflict("其他简历版本或草稿含有所选资料的副本，本次已保留全部资料。");
        int version = db.update("""
                DELETE FROM resume_versions r WHERE r.account_id=? AND r.version=2 AND r.draft_revision=2
                  AND r.upload_request_id IS NULL AND r.content->'profile'->>'name'='VioletFixtureResume'
                  AND EXISTS (SELECT 1 FROM resume_versions newer WHERE newer.account_id=r.account_id AND newer.version>r.version)
                """, owner);
        int file = db.update("""
                DELETE FROM mentor_files WHERE id=? AND conversation_id=? AND sha256=? AND file_name='紫藤样本.pdf'
                """, fixture.selectedFile(), fixture.conversation(), fixture.fileHash());
        int ocr = db.update("""
                DELETE FROM mentor_document_ocr o WHERE o.account_id=? AND o.sha256=?
                  AND o.status='READY' AND o.body='VioletFixtureOCR'
                  AND NOT EXISTS (SELECT 1 FROM mentor_pdf_scans s WHERE s.account_id=o.account_id AND s.sha256=o.sha256)
                """, owner, fixture.fileHash());
        if (version != 1 || file != 1 || ocr != 1) throw conflict("原件已变更，已撤销本次清理");
    }

    private ResponseStatusException conflict(String detail) {
        return new ResponseStatusException(HttpStatus.CONFLICT, detail);
    }
}
