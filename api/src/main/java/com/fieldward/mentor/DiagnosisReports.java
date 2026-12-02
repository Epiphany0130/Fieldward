package com.fieldward.mentor;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Stores only the final report and answer highlights, never a transcript. */
@Service
public class DiagnosisReports {
    private final JdbcTemplate db;
    private final CapabilityService capabilities;
    private final JsonMapper json;
    private final MentorResumeMapper resumes;
    DiagnosisReports(JdbcTemplate db, CapabilityService capabilities, JsonMapper json, MentorResumeMapper resumes) { this.db=db; this.capabilities=capabilities; this.json=json; this.resumes=resumes; }
    public record Finding(String capabilityId, String outcome, String highlight) {}
    public record Input(String directionId, String summary, List<Finding> findings, String presentationAdvice) {}
    public record Report(UUID sessionId, String directionId, String summary, List<Finding> findings, List<String> pending, List<String> routeTasks, String presentation) {}
    public record RouteItem(String capabilityId, String title, String objective) {}
    public record Context(String purpose, String directionId, String resume, List<RouteItem> route, long epoch) {
        public Context(String purpose, String directionId, String resume, List<RouteItem> route) { this(purpose, directionId, resume, route, 0); }
    }
    @Transactional(readOnly=true)
    public Context context(long account, UUID session) {
        var contexts = db.query("SELECT c.direction_id,c.resume_snapshot,c.route_version,s.diagnosis_epoch FROM diagnosis_session_context c JOIN realtime_sessions s ON s.id=c.session_id WHERE s.id=? AND s.account_id=? AND s.purpose='DIAGNOSIS' AND s.status='ACTIVE' AND c.resume_snapshot IS NOT NULL AND c.route_version IS NOT NULL",
            (r,n)->new Object[]{r.getString(1),r.getString(2),r.getInt(3),r.getLong(4)}, session, account);
        if (contexts.isEmpty()) throw missing();
        var row = contexts.getFirst();
        return new Context("DIAGNOSIS", (String) row[0], (String) row[1], route((String) row[0], (Integer) row[2]), (Long) row[3]);
    }
    private List<RouteItem> route(String direction, int version) {
        return db.query("SELECT capability_id,title,objective FROM career_route_items WHERE direction_id=? AND version=? ORDER BY position", (r,n)->new RouteItem(r.getString(1),r.getString(2),r.getString(3)), direction, version);
    }
    private ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND, "诊断报告不存在"); }
    private ResponseStatusException conflict() { return new ResponseStatusException(HttpStatus.CONFLICT, "诊断报告已存在或会话未完成"); }
    @Transactional
    public void bind(long account, UUID session, String direction) {
        var row = db.query("SELECT purpose,status FROM realtime_sessions WHERE id=? AND account_id=? FOR UPDATE", (r,n)->new String[]{r.getString(1),r.getString(2)}, session, account).stream().findFirst().orElseThrow(this::missing);
        var bound = db.query("SELECT direction_id FROM diagnosis_session_context WHERE session_id=?", (r,n)->r.getString(1), session);
        if (!bound.isEmpty()) {
            if (!bound.getFirst().equals(direction)) throw conflict();
            return;
        }
        if (!"DIAGNOSIS".equals(row[0]) || !"ACTIVE".equals(row[1])) throw conflict();
        var current = db.query("SELECT a.direction_id, (SELECT max(version) FROM career_route_versions WHERE direction_id=a.direction_id) FROM career_targets t JOIN career_assessments a ON a.id=t.assessment_id AND a.account_id=t.account_id WHERE t.account_id=?", (r,n)->new Object[]{r.getString(1),r.getObject(2)}, account).stream().findFirst().orElseThrow(this::missing);
        if (!current[0].equals(direction) || current[1] == null) throw conflict();
        var resume = resumes.latestForAccount(account);
        if (resume == null || !resume.readable() || resume.body() == null || resume.body().isBlank())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "简历文本尚未就绪");
        db.update("INSERT INTO diagnosis_session_context(session_id,direction_id,resume_snapshot,route_version,resume_version) VALUES (?,?,?,?,?)", session, direction, resume.body(), current[1],resume.version());
    }
    @Transactional(readOnly=true)
    public boolean hasCompleted(long account) { return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM diagnosis_reports WHERE account_id=?)", Boolean.class, account)); }
    public record LearningRoute(String accountId, String directionId, String directionTitle, int version,
                                List<CapabilityService.RouteCapability> capabilities, Report diagnosis) {}

    @Transactional(readOnly=true, isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public LearningRoute learningRoute(long account, String direction) {
        var report = db.query("""
                SELECT r.report::text FROM diagnosis_reports r
                JOIN realtime_sessions s ON s.id=r.session_id AND s.account_id=r.account_id
                    AND s.purpose='DIAGNOSIS' AND s.status='COMPLETED'
                JOIN career_targets t ON t.account_id=r.account_id
                JOIN career_assessments a ON a.id=t.assessment_id AND a.account_id=t.account_id
                WHERE r.account_id=? AND a.direction_id=? AND r.report->>'directionId'=a.direction_id
                ORDER BY r.created_at DESC, r.session_id LIMIT 1
                """, (row,n) -> json.readValue(row.getString(1),Report.class), account, direction)
                .stream().findFirst().orElse(null);
        var route = capabilities.currentRoute(account, direction, report != null);
        String title = db.queryForObject("SELECT title FROM career_directions WHERE id=?", String.class, direction);
        return new LearningRoute(Long.toString(account), route.directionId(), title, route.version(), route.capabilities(), report);
    }
    @Transactional(readOnly=true)
    public List<Report> list(long account) { return db.query("SELECT report::text FROM diagnosis_reports WHERE account_id=? ORDER BY created_at DESC,session_id",(r,n)->json.readValue(r.getString(1),Report.class),account); }
    @Transactional(readOnly=true)
    public Report get(long account, UUID session) {
        return db.query("SELECT report::text FROM diagnosis_reports WHERE account_id=? AND session_id=?", (r,n)->json.readValue(r.getString(1), Report.class), account, session).stream().findFirst().orElseThrow(this::missing);
    }
    @Transactional
    public Report completeAtEpoch(long account, UUID session, String request, Input input, long epoch) {
        if (epoch < 0) throw new IllegalArgumentException("invalid epoch");
        var rows = db.query("SELECT diagnosis_epoch,status,purpose FROM realtime_sessions WHERE id=? AND account_id=? FOR UPDATE",
            (r,n)->new Object[]{r.getLong(1),r.getString(2),r.getString(3)}, session, account);
        if (rows.isEmpty() || ((Long) rows.getFirst()[0]) != epoch || !"COMPLETED".equals(rows.getFirst()[1]) || !"DIAGNOSIS".equals(rows.getFirst()[2])) throw conflict();
        return complete(account, session, request, input);
    }
    @Transactional
    public Report complete(long account, UUID session, String request, Input input) {
        if (request == null || request.isBlank() || request.length()>150 || input == null || input.directionId()==null || input.summary()==null || input.summary().length()>2000 || input.findings()==null || input.findings().size()>100 || (input.presentationAdvice()!=null && input.presentationAdvice().length()>500)) throw new IllegalArgumentException("invalid report");
        record Binding(String purpose, String mode, String status, String lighting, boolean local, String framing) {}
        var binding = db.query("""
                SELECT purpose,mode,status,local_diagnosis_lighting,local_synthetic,local_video_framing
                FROM realtime_sessions WHERE id=? AND account_id=? FOR UPDATE
                """, (r,n) -> new Binding(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getBoolean(5),r.getString(6)),
                session,account).stream().findFirst().orElseThrow(this::missing);
        Input storedInput = input;
        if ("VIDEO".equals(binding.mode()) && binding.local()) {
            if (binding.lighting() == null) throw conflict();
            String advice = com.fieldward.realtime.LocalCallLighting.valueOf(binding.lighting()).suggestion();
            // A legacy completed report retains the exact normalized input used for idempotent recovery.
            if (binding.framing()!=null) advice += com.fieldward.realtime.LocalCallFraming.valueOf(binding.framing()).suggestion();
            storedInput = new Input(input.directionId(),input.summary(),input.findings(),advice);
        }
        var existing = db.query("SELECT request_id,input::text FROM diagnosis_reports WHERE session_id=? AND account_id=?", (r,n)->new String[]{r.getString(1),r.getString(2)}, session, account);
        if (!existing.isEmpty()) {
            if (!request.equals(existing.getFirst()[0]) || !json.readTree(existing.getFirst()[1]).equals(json.valueToTree(storedInput))) throw conflict();
            return get(account, session);
        }
        if (!"DIAGNOSIS".equals(binding.purpose()) || !"COMPLETED".equals(binding.status())) throw conflict();
        var direction = db.query("SELECT direction_id FROM diagnosis_session_context WHERE session_id=?", (r,n)->r.getString(1), session).stream().findFirst().orElseThrow(this::conflict);
        if (!direction.equals(input.directionId())) throw conflict();
        var versions = db.query("SELECT route_version FROM diagnosis_session_context WHERE session_id=? AND route_version IS NOT NULL", (r,n)->r.getInt(1), session);
        if (versions.isEmpty()) throw conflict();
        var route = route(direction, versions.getFirst());
        var ids = route.stream().map(RouteItem::capabilityId).toList();
        if (input.findings().stream().anyMatch(f -> f==null || !ids.contains(f.capabilityId()) || !Set.of("PASSED","NEEDS_PRACTICE","PENDING").contains(f.outcome()) || f.highlight()==null || f.highlight().length()>500) || input.findings().stream().map(Finding::capabilityId).distinct().count()!=input.findings().size()) throw new IllegalArgumentException("invalid findings");
        for (var finding : input.findings()) capabilities.recordEvidence(account, finding.capabilityId(), new CapabilityService.EvidenceInput("DIAGNOSIS", session.toString(), finding.outcome()));
        var assessed = input.findings().stream().filter(f -> !f.outcome().equals("PENDING")).map(Finding::capabilityId).toList();
        var pending = ids.stream().filter(id -> !assessed.contains(id)).toList();
        var tasks = route.stream().filter(c -> input.findings().stream().noneMatch(f -> f.capabilityId().equals(c.capabilityId()) && f.outcome().equals("PASSED"))).map(RouteItem::objective).toList();
        String presentation = "PHONE".equals(binding.mode()) ? "未评估" : storedInput.presentationAdvice();
        if (presentation == null || presentation.isBlank()) presentation = "暂无建议";
        var report = new Report(session,input.directionId(),input.summary(),List.copyOf(input.findings()),pending,tasks,presentation);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,?,CAST(? AS jsonb),CAST(? AS jsonb))", session, account, request, json.writeValueAsString(storedInput), json.writeValueAsString(report));
        return report;
    }
}
