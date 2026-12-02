package com.fieldward.mentor;

import com.fieldward.credits.CreditService;
import com.fieldward.realtime.RealtimeSessionService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Service
class StudentDiagnoses {
    private final JdbcTemplate db;
    private final JsonMapper json;
    private final DiagnosisSessions starts;
    private final DiagnosisReports reports;
    private final DiagnosisAtomicCompletion completion;
    private final RealtimeSessionService sessions;
    private final CreditService credits;
    private final StudentDiagnosisModel model;
    private final ForgetSourceBarrier sourceBarrier;
    private final ProviderUsage providerUsage;

    StudentDiagnoses(JdbcTemplate db, JsonMapper json, DiagnosisSessions starts, DiagnosisReports reports,
                     DiagnosisAtomicCompletion completion, RealtimeSessionService sessions, CreditService credits,
                     StudentDiagnosisModel model, ForgetSourceBarrier sourceBarrier, ProviderUsage providerUsage) {
        this.providerUsage=providerUsage;
        this.db=db; this.json=json; this.starts=starts; this.reports=reports; this.completion=completion;
        this.sessions=sessions; this.credits=credits; this.model=model; this.sourceBarrier=sourceBarrier;
    }

    record Turn(UUID requestId, StudentDiagnosisModel.Question question, String points,
                String outcome, String quote, String basis) {}
    record State(List<String> modules, StudentDiagnosisModel.Question current, List<Turn> turns) {
        static State empty() { return new State(List.of(),null,List.of()); }
    }
    record View(String accountId, UUID sessionId, String directionId, String mode, String status,
                int revision, String question, boolean readyToFinish) {}
    record Availability(String accountId, boolean providerConfigured, CreditService.CallAvailability credits, View progress) {}
    record Row(UUID id, String direction, String mode, String status, int segment, int revision, State state) {
        View view(long owner) {
            return new View(Long.toString(owner),id,direction,mode,status,revision,
                    state.current()==null ? "" : state.current().question(),state.current()==null && !state.turns().isEmpty());
        }
    }

    private static final String SELECT = """
            SELECT d.session_id,c.direction_id,s.mode,s.status,s.segment,s.revision,d.state::text
            FROM desktop_diagnoses d JOIN realtime_sessions s ON s.id=d.session_id
            JOIN diagnosis_session_context c ON c.session_id=d.session_id WHERE s.account_id=?
            """;
    private Row row(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Row(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),rs.getString(4),rs.getInt(5),rs.getInt(6),
                json.readValue(rs.getString(7),State.class));
    }
    private Row owned(long owner,UUID id) {
        return db.query(SELECT+" AND d.session_id=? FOR UPDATE OF d,s",this::row,owner,id).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,"找不到本次诊断。"));
    }
    private Row latest(long owner,String direction) {
        return db.query(SELECT+" AND c.direction_id=? ORDER BY s.created_at DESC,d.session_id LIMIT 1",
                this::row,owner,direction).stream().findFirst().orElse(null);
    }

    @Transactional(readOnly=true)
    public Availability current(long owner,String direction) {
        var row = latest(owner,direction);
        return new Availability(Long.toString(owner),model.configured(),credits.callAvailability(owner,"DIAGNOSIS"),
                row==null ? null : row.view(owner));
    }

    @Transactional
    public View start(long owner,String direction,String mode,UUID requestId) {
        String request = "desktop-diagnosis:"+requestId;
        sourceBarrier.lock(owner);
        sessions.lockStartRequest(request);
        db.queryForObject("SELECT id FROM accounts WHERE id=? FOR UPDATE",Long.class,owner);
        var replay = db.query(SELECT+" AND s.start_request=?",this::row,owner,request);
        if (!replay.isEmpty()) {
            var row = replay.getFirst();
            if (!row.mode().equals(mode) || !row.direction().equals(direction)) throw conflict("开始请求已用于其他诊断。");
            return row.view(owner);
        }
        if (!model.configured()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"尚未配置 MiMo，暂时无法开始诊断。");
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM career_targets t JOIN career_assessments a
                  ON a.id=t.assessment_id AND a.account_id=t.account_id WHERE t.account_id=? AND a.direction_id=?)
                """,Boolean.class,owner,direction))) throw conflict("求职方向已变更，请重新打开诊断。");
        var previous = latest(owner,direction);
        if (previous!=null && !"COMPLETED".equals(previous.status())) {
            if (!mode.equals(previous.mode())) throw conflict("请用原通话方式继续上次诊断。");
            return previous.view(owner);
        }
        providerUsage.checkDesktopCapacity(owner,"DESKTOP_DIAGNOSIS");
        var session = starts.start(owner,direction,mode,request);
        db.update("INSERT INTO desktop_diagnoses(session_id,state) VALUES (?,CAST(? AS jsonb))",session.id(),json.writeValueAsString(State.empty()));
        return owned(owner,session.id()).view(owner);
    }

    /** Check the turn and commit its dispatch id before contacting a billable provider. */
    @Transactional
    public View admit(long owner, UUID id, UUID request, Integer revision, String points) {
        var row = owned(owner,id);
        if (row.status().equals("COMPLETED")) return row.view(owner);
        var state = row.state();
        if (revision!=null) {
            var turns = state.turns();
            if (turns.stream().anyMatch(turn -> turn.requestId().equals(request))) {
                if (revision>=turns.size() || !turns.get(revision).requestId().equals(request)
                        || !turns.get(revision).points().equals(MentorResumes.redactContacts(points.strip())))
                    throw conflict("该请求与已保存的回答不一致。");
                return row.view(owner);
            }
            if (revision!=turns.size() || state.current()==null) throw conflict("诊断进度已更新，请重新打开当前问题。");
        } else if (state.current()!=null || !state.turns().isEmpty()) {
            resumeIfPaused(owner,id,row);
            return owned(owner,id).view(owner);
        }
        if (!model.configured()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"尚未配置 MiMo，暂时无法继续诊断。");
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM desktop_diagnosis_dispatches WHERE session_id=?
                             AND (request_id=? OR lease_until>clock_timestamp()))
                """,Boolean.class,id,request))) throw conflict("本轮模型请求已发出，请刷新进度。若上次结果丢失，可明确重新请求本轮分析。");
        resumeIfPaused(owner,id,row);
        db.update("UPDATE desktop_diagnosis_dispatches SET lease_until=NULL WHERE session_id=? AND lease_until IS NOT NULL",id);
        db.update("""
                INSERT INTO desktop_diagnosis_dispatches(session_id,request_id,lease_until)
                VALUES (?,?,clock_timestamp()+interval '45 seconds')
                """,id,request);
        providerUsage.admitDesktop(usage(owner,owned(owner,id),(revision==null ? "plan:" : "answer:")+request));
        sessions.markProviderStarted(owner,id);
        db.update("UPDATE realtime_sessions SET updated_at=clock_timestamp() WHERE id=?",id);
        return null;
    }

    private void resumeIfPaused(long owner,UUID id,Row row) {
        if (row.status().equals("PAUSED")) {
            // The standard idle sweep pauses started segments with their original reservation intact.
            int restored = db.update("""
                    UPDATE realtime_sessions s SET status='ACTIVE',updated_at=now() WHERE s.id=? AND EXISTS(
                       SELECT 1 FROM realtime_provider_gate g JOIN credit_reservations r
                       ON r.request_id='realtime:'||s.id||':'||s.segment AND r.account_id=s.account_id
                       WHERE g.session_id=s.id AND g.segment=s.segment AND g.state='STARTED' AND r.status='ACTIVE')
                    """,id);
            if (restored==0) sessions.resume(owner,id);
        }
    }

    @Transactional
    public void releaseDispatch(UUID id, UUID request) {
        db.update("UPDATE desktop_diagnosis_dispatches SET lease_until=NULL WHERE session_id=? AND request_id=?",id,request);
    }
    private void requireDispatch(UUID id,UUID request) {
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM desktop_diagnosis_dispatches WHERE session_id=? AND request_id=?
                             AND lease_until>clock_timestamp())
                """,Boolean.class,id,request))) throw conflict("本轮请求已经过期，请重新进入诊断。");
    }

    @Transactional
    public View question(long owner,UUID id,UUID request) {
        var row = owned(owner,id);
        if (row.state().current()!=null || !row.state().turns().isEmpty() || row.status().equals("COMPLETED")) return row.view(owner);
        requireDispatch(id,request);
        var plan = model.plan(reports.context(owner,id),usage(owner,row,"plan:"+request));
        releaseDispatch(id,request);
        return save(owner,row,new State(plan.modules(),plan.first(),List.of()));
    }

    @Transactional
    public View answer(long owner,UUID id,int revision,UUID request,String points) {
        var row = owned(owner,id);
        if (row.status().equals("COMPLETED")) return row.view(owner);
        var state = row.state();
        var turns = state.turns();
        String redacted = MentorResumes.redactContacts(points.strip());
        requireDispatch(id,request);
        if (!row.status().equals("ACTIVE") || revision!=turns.size() || state.current()==null)
            throw conflict("诊断进度已更新，请重新打开当前问题。");
        var assessed = model.assess(reports.context(owner,id),state,redacted,usage(owner,row,"answer:"+request));
        releaseDispatch(id,request);
        var saved = new ArrayList<>(turns);
        saved.add(new Turn(request,state.current(),redacted,assessed.outcome(),assessed.quote(),assessed.basis()));
        var next = saved.size()>=6 ? null : assessed.next();
        sessions.checkpoint(owner,id,saved.size(),"已保存 "+saved.size()+" 轮回答要点。");
        return save(owner,row,new State(state.modules(),next,List.copyOf(saved)));
    }

    @Transactional
    public DiagnosisReports.Report complete(long owner,UUID id,String presentation) {
        sourceBarrier.lock(owner);
        var row = owned(owner,id);
        if (row.status().equals("COMPLETED")) return reports.get(owner,id);
        if (row.state().turns().isEmpty()) throw conflict("至少回答一个问题后才能生成诊断报告。");
        if (!row.status().equals("ACTIVE")) throw conflict("请先继续上次诊断。");
        var findings = new LinkedHashMap<String,DiagnosisReports.Finding>();
        int round=0;
        for (var turn : row.state().turns()) {
            round++;
            String capability = turn.question().capabilityId();
            var prior = findings.get(capability);
            if (prior!=null && "PENDING".equals(turn.outcome())) continue;
            findings.put(capability,new DiagnosisReports.Finding(capability,turn.outcome(),
                    "第"+round+"轮要点「"+turn.quote()+"」。"+turn.basis()));
        }
        String summary = "本次围绕 "+row.state().modules().size()+" 个重点模块展开，完成 "+round+" 轮回答。";
        var input = new DiagnosisReports.Input(row.direction(),summary,List.copyOf(findings.values()),
                presentation==null || presentation.isBlank() ? "画面未评估" : presentation.strip());
        var report = completion.complete(owner,id,"desktop-finish:"+id,"desktop-report:"+id,reports.context(owner,id).epoch(),input);
        db.update("UPDATE diagnosis_session_context SET resume_snapshot=NULL WHERE session_id=?",id);
        save(owner,row,State.empty());
        db.update("DELETE FROM desktop_diagnosis_dispatches WHERE session_id=?",id);
        return report;
    }

    /** Release abandoned starts which never dispatched a provider request. */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000,initialDelay=60000)
    @Transactional
    public void expireUnopened() {
        var stale = db.query("""
                SELECT s.account_id,s.id FROM realtime_sessions s JOIN desktop_diagnoses d ON d.session_id=s.id
                JOIN realtime_provider_gate g ON g.session_id=s.id AND g.segment=s.segment
                WHERE s.status='ACTIVE' AND g.state='NOT_STARTED' AND s.updated_at<now()-interval '30 minutes'
                ORDER BY s.updated_at LIMIT 20 FOR UPDATE OF s SKIP LOCKED
                """,(rs,n) -> java.util.Map.entry(rs.getLong(1),rs.getObject(2,UUID.class)));
        for (var call : stale) sessions.abortBeforeProvider(call.getKey(),call.getValue());
    }

    private View save(long owner,Row row,State state) {
        db.update("UPDATE desktop_diagnoses SET state=CAST(? AS jsonb) WHERE session_id=?",json.writeValueAsString(state),row.id());
        return new Row(row.id(),row.direction(),row.mode(),row.status(),row.segment(),state.turns().size(),state).view(owner);
    }
    private MentorModel.UsageContext usage(long owner,Row row,String operation) {
        return new MentorModel.UsageContext(owner,"DESKTOP_DIAGNOSIS",row.id()+":"+operation,"realtime:"+row.id()+":"+row.segment());
    }
    private ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT,message); }
}
