package com.fieldward.mentor;

import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Challenges never modify the original evidence; a subsequent Mentor verification is required. */
@Service
class CapabilityChallenges {
    private static final String SELECT_CHALLENGES = """
        SELECT c.*, v.outcome AS verification_outcome, v.feedback AS verification_feedback, v.question AS verification_question, revision.relation AS reassessment_relation, revision.completed_at AS reassessed_at
        FROM capability_challenges c LEFT JOIN learning_verifications v
          ON v.id=c.verification_id AND v.account_id=c.account_id AND v.evidence_id=c.verification_evidence_id
        LEFT JOIN challenge_reassessments revision ON revision.challenge_id=c.id AND revision.account_id=c.account_id AND revision.evidence_id=c.verification_evidence_id
        """;
    private final JdbcTemplate db;
    CapabilityChallenges(JdbcTemplate db) { this.db=db; }
    record Challenge(long id, Long originalEvidenceId, String capabilityId, String explanation, String status,
                     Long verificationEvidenceId, OffsetDateTime createdAt, Long jobVersionId, String requirementTitle, String requirementText, String originalRequirementCapabilityId, Long assessmentId, String reportExcerpt, Long verificationId, java.util.UUID diagnosisSessionId, String verificationOutcome, String verificationFeedback, String reassessmentRelation, Long parentChallengeId, String verificationQuestion, OffsetDateTime reassessedAt) {}
    private final org.springframework.jdbc.core.RowMapper<Challenge> row = (r,n) -> new Challenge(r.getLong("id"),r.getObject("original_evidence_id",Long.class),r.getString("capability_id"),r.getString("explanation"),r.getString("status"),r.getObject("verification_evidence_id",Long.class),r.getObject("created_at",OffsetDateTime.class),r.getObject("job_version_id",Long.class),r.getString("requirement_title"),r.getString("requirement_text"),r.getString("original_requirement_capability_id"),r.getObject("assessment_id",Long.class),r.getString("report_excerpt"),r.getObject("verification_id",Long.class),r.getObject("diagnosis_session_id",java.util.UUID.class),r.getString("verification_outcome"),r.getString("verification_feedback"),r.getString("reassessment_relation"),r.getObject("parent_challenge_id",Long.class),r.getString("verification_question"),r.getObject("reassessed_at",OffsetDateTime.class));
    @Transactional
    Challenge create(long account, String request, long original, String explanation) {
        if (request==null || request.isBlank() || request.length()>128 || request.indexOf(0)>=0 || explanation==null || explanation.isBlank() || explanation.length()>4000 || explanation.indexOf(0)>=0) throw bad();
        var ids=db.query("SELECT capability_id FROM capability_evidence WHERE id=? AND account_id=? AND source_type IN ('DIAGNOSIS','LEARNING','INTERVIEW','LEGACY_VERIFICATION','LEGACY_ASSESSMENT','SELF_REPORT')",(r,n)->r.getString(1),original,account);
        if (ids.isEmpty()) throw missing();
        db.update("INSERT INTO capability_challenges(account_id,request_id,original_evidence_id,capability_id,explanation) VALUES (?,?,?,?,?) ON CONFLICT(account_id,request_id) DO NOTHING",account,request,original,ids.getFirst(),explanation);
        var found=db.query(SELECT_CHALLENGES + " WHERE c.account_id=? AND c.request_id=?",row,account,request).getFirst();
        if(!java.util.Objects.equals(found.originalEvidenceId(),original) || !found.explanation().equals(explanation)) throw conflict();
        return found;
    }
    @Transactional Challenge createJob(long account,String request,long version,String title,String sourceText,String capability,String explanation) {
        if (request==null || request.isBlank() || request.length()>128 || request.indexOf(0)>=0 || title==null || title.isBlank() || title.length()>200 || sourceText==null || sourceText.isBlank() || sourceText.length()>1000 || explanation==null || explanation.isBlank() || explanation.length()>4000 || explanation.indexOf(0)>=0) throw bad();
        var existing=db.query(SELECT_CHALLENGES + " WHERE c.account_id=? AND c.request_id=?",row,account,request);
        if (!existing.isEmpty()) {
            var found=existing.getFirst();
            if (!java.util.Objects.equals(found.jobVersionId(),version) || !java.util.Objects.equals(found.requirementTitle(),title) || !java.util.Objects.equals(found.requirementText(),sourceText) || !java.util.Objects.equals(db.queryForObject("SELECT original_requirement_capability_id FROM capability_challenges WHERE id=?",String.class,found.id()),capability) || !found.explanation().equals(explanation)) throw conflict();
            return found;
        }
        boolean valid=Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM job_requirement_snapshots s JOIN job_versions v ON v.id=s.job_version_id
              JOIN jobs j ON j.id=v.job_id JOIN job_sources src ON src.id=j.source_id,
              LATERAL jsonb_array_elements(s.requirements) r
              WHERE s.job_version_id=? AND s.status='READY' AND j.status='ACTIVE' AND src.authorized
                AND v.id=(SELECT max(id) FROM job_versions WHERE job_id=j.id)
                AND r->>'title'=? AND r->>'sourceText'=? AND position(? in v.requirements)>0
                AND r->>'capabilityId' IS NOT DISTINCT FROM ?
                AND (CAST(? AS text) IS NULL OR EXISTS(SELECT 1 FROM career_capabilities WHERE id=?)))
            """,Boolean.class,version,title,sourceText,sourceText,capability,capability,capability));
        if (!valid) throw missing();
        db.update("INSERT INTO capability_challenges(account_id,request_id,job_version_id,requirement_title,requirement_text,capability_id,original_requirement_capability_id,explanation) VALUES (?,?,?,?,?,?,?,?) ON CONFLICT(account_id,request_id) DO NOTHING",account,request,version,title,sourceText,capability,capability,explanation);
        var found=db.query(SELECT_CHALLENGES + " WHERE c.account_id=? AND c.request_id=?",row,account,request).getFirst();
        boolean same=Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM capability_challenges WHERE id=? AND job_version_id=? AND requirement_title=? AND requirement_text=?)",Boolean.class,found.id(),version,title,sourceText));
        if(!same || !java.util.Objects.equals(found.capabilityId(),capability) || !found.explanation().equals(explanation)) throw conflict();
        return found;
    }
    @Transactional Challenge createReport(long account,String request,long assessment,String excerpt,String explanation) {
        if (request==null || request.isBlank() || request.length()>128 || request.indexOf(0)>=0 || excerpt==null || excerpt.isBlank() || excerpt.length()>1000 || excerpt.indexOf(0)>=0 || explanation==null || explanation.isBlank() || explanation.length()>4000 || explanation.indexOf(0)>=0) throw bad();
        var existing=db.query(SELECT_CHALLENGES + " WHERE c.account_id=? AND c.request_id=?",row,account,request);
        if (!existing.isEmpty()) {
            var found=existing.getFirst();
            if (!java.util.Objects.equals(found.assessmentId(),assessment) || !java.util.Objects.equals(found.reportExcerpt(),excerpt) || !found.explanation().equals(explanation)) throw conflict();
            return found;
        }
        boolean valid=Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM career_assessments a, LATERAL jsonb_path_query(a.report, '$.**') node WHERE a.id=? AND a.account_id=? AND a.status='READY' AND jsonb_typeof(node)='string' AND position(? in (node #>> '{}'))>0)",Boolean.class,assessment,account,excerpt));
        if(!valid) throw missing();
        db.update("INSERT INTO capability_challenges(account_id,request_id,assessment_id,report_excerpt,explanation) VALUES (?,?,?,?,?) ON CONFLICT(account_id,request_id) DO NOTHING",account,request,assessment,excerpt,explanation);
        var found=db.query(SELECT_CHALLENGES + " WHERE c.account_id=? AND c.request_id=?",row,account,request).getFirst();
        if (!java.util.Objects.equals(found.assessmentId(),assessment) || !java.util.Objects.equals(found.reportExcerpt(),excerpt) || !found.explanation().equals(explanation)) throw conflict();
        return found;
    }
    @Transactional Challenge createDiagnosis(long account,String request,java.util.UUID session,String excerpt,String explanation) {
        if (request==null || request.isBlank() || request.length()>128 || request.indexOf(0)>=0 || session==null || excerpt==null || excerpt.isBlank() || excerpt.length()>1000 || excerpt.indexOf(0)>=0 || explanation==null || explanation.isBlank() || explanation.length()>4000 || explanation.indexOf(0)>=0) throw bad();
        var existing=db.query(SELECT_CHALLENGES + " WHERE c.account_id=? AND c.request_id=?",row,account,request);
        if (!existing.isEmpty()) { var found=existing.getFirst(); if(!java.util.Objects.equals(found.diagnosisSessionId(),session) || !java.util.Objects.equals(found.reportExcerpt(),excerpt) || !found.explanation().equals(explanation)) throw conflict(); return found; }
        boolean valid=Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM diagnosis_reports d, LATERAL jsonb_path_query(d.report, '$.**') node WHERE d.session_id=? AND d.account_id=? AND jsonb_typeof(node)='string' AND position(? in (node #>> '{}'))>0)",Boolean.class,session,account,excerpt));
        if(!valid) throw missing();
        db.update("INSERT INTO capability_challenges(account_id,request_id,diagnosis_session_id,report_excerpt,explanation) VALUES (?,?,?,?,?) ON CONFLICT(account_id,request_id) DO NOTHING",account,request,session,excerpt,explanation);
        var found=db.query(SELECT_CHALLENGES + " WHERE c.account_id=? AND c.request_id=?",row,account,request).getFirst();
        if(!java.util.Objects.equals(found.diagnosisSessionId(),session) || !java.util.Objects.equals(found.reportExcerpt(),excerpt) || !found.explanation().equals(explanation)) throw conflict();
        return found;
    }
    @Transactional Challenge selectCapability(long account,long id,String capability) {
        if (capability == null || capability.isBlank() || capability.length()>200) throw bad();
        int updated=db.update("""
            UPDATE capability_challenges SET capability_id=? WHERE id=? AND account_id=? AND (job_version_id IS NOT NULL OR assessment_id IS NOT NULL OR diagnosis_session_id IS NOT NULL)
              AND original_requirement_capability_id IS NULL AND status='PENDING' AND verification_id IS NULL
              AND EXISTS (SELECT 1 FROM career_capabilities WHERE id=?)
            """,capability,id,account,capability);
        if (updated!=1) throw conflict();
        return get(account,id);
    }
    @Transactional Challenge followup(long account,long id,String request) {
        if (request==null || request.isBlank() || request.length()>128 || request.indexOf(0)>=0) throw bad();
        var original=get(account,id);
        if (!"CAPABILITY_VERIFIED".equals(original.status())) throw conflict();
        db.update("""
            INSERT INTO capability_challenges(account_id,request_id,parent_challenge_id,capability_id,original_requirement_capability_id,
                job_version_id,requirement_title,requirement_text,assessment_id,diagnosis_session_id,report_excerpt,explanation)
            SELECT account_id,?,id,capability_id,original_requirement_capability_id,job_version_id,requirement_title,
                requirement_text,assessment_id,diagnosis_session_id,report_excerpt,explanation
            FROM capability_challenges WHERE id=? AND account_id=? AND status='CAPABILITY_VERIFIED'
            ON CONFLICT(account_id,request_id) DO NOTHING
            """,request,id,account);
        var parent=db.query("SELECT parent_challenge_id FROM capability_challenges WHERE account_id=? AND request_id=?",(r,n)->r.getObject(1,Long.class),account,request);
        if(parent.isEmpty() || !java.util.Objects.equals(parent.getFirst(),id)) throw conflict();
        return db.query(SELECT_CHALLENGES + " WHERE c.account_id=? AND c.request_id=?",row,account,request).getFirst();
    }
    record CatalogItem(String id,String title) {}
    @Transactional(readOnly=true) List<CatalogItem> catalog() { return db.query("SELECT id,title FROM career_capabilities ORDER BY title,id",(r,n)->new CatalogItem(r.getString(1),r.getString(2))); }
    @Transactional(readOnly=true) Challenge get(long account,long id) { return db.query(SELECT_CHALLENGES + " WHERE c.account_id=? AND c.id=?",row,account,id).stream().findFirst().orElseThrow(this::missing); }
    @Transactional(readOnly=true) List<Challenge> list(long account) { return db.query(SELECT_CHALLENGES + " WHERE c.account_id=? ORDER BY c.id DESC",row,account); }
    @Transactional void bindVerification(long account, long id, long verification) {
        int changed;
        try { changed = db.update("""
            UPDATE capability_challenges c SET verification_id=?
            WHERE c.account_id=? AND c.id=? AND c.status='PENDING'
              AND (c.verification_id IS NULL OR c.verification_id=?)
              AND EXISTS (SELECT 1 FROM learning_verifications v WHERE v.id=? AND v.account_id=c.account_id
                AND v.capability_id=c.capability_id AND (c.verification_id=v.id OR (v.question IS NULL AND v.answer IS NULL)) AND v.created_at >= c.created_at)
            """,verification,account,id,verification,verification); }
        catch (org.springframework.dao.DataIntegrityViolationException duplicate) { throw conflict(); }
        if (changed != 1) throw conflict();
    }
    @Transactional Challenge resolve(long account,long id,long evidence) {
        var challenge=db.query(SELECT_CHALLENGES + " WHERE c.account_id=? AND c.id=? FOR UPDATE OF c",row,account,id).stream().findFirst().orElseThrow(this::missing);
        if (challenge.verificationEvidenceId()!=null) { if (challenge.verificationEvidenceId()!=evidence) throw conflict(); return challenge; }
        boolean valid=Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM learning_verifications v JOIN capability_evidence e ON e.id=v.evidence_id WHERE v.id=(SELECT verification_id FROM capability_challenges WHERE id=? AND account_id=?) AND v.account_id=? AND v.capability_id=? AND v.evidence_id=? AND v.created_at>=? AND v.answer IS NOT NULL AND v.outcome=e.outcome AND e.account_id=v.account_id AND e.capability_id=v.capability_id AND e.source_type='LEARNING' AND e.id>COALESCE(?,0))",Boolean.class,id,account,account,challenge.capabilityId(),evidence,challenge.createdAt(),challenge.originalEvidenceId()));
        if(!valid) throw conflict();
        db.update("UPDATE capability_challenges SET status=CASE WHEN (assessment_id IS NOT NULL OR job_version_id IS NOT NULL OR diagnosis_session_id IS NOT NULL) THEN 'CAPABILITY_VERIFIED' ELSE 'RESOLVED' END,verification_evidence_id=? WHERE id=? AND account_id=?",evidence,id,account);
        return get(account,id);
    }
    private ResponseStatusException bad() { return new ResponseStatusException(HttpStatus.BAD_REQUEST,"无效的质疑内容"); }
    private ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND,"找不到能力判断或质疑"); }
    private ResponseStatusException conflict() { return new ResponseStatusException(HttpStatus.CONFLICT,"请先完成这项能力的进一步核验"); }
}
