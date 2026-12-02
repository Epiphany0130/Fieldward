package com.fieldward.realtime;

import com.fieldward.account.AccountPrincipal;
import com.fieldward.mentor.ForgetSourceBarrier;
import com.fieldward.mentor.InterviewReports;
import com.fieldward.mentor.InterviewSessions;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Local synthetic audio interviews with optional single-frame lighting advice. */
@RestController
@Profile("local-interview")
class LocalInterviewController {
    private final JdbcTemplate db;
    private final InterviewSessions interviews;
    private final InterviewReports reports;
    private final RealtimeSessionService sessions;
    private final RealtimeAuthorization auth;
    private final RealtimeGrantConsumption grants;
    private final ForgetSourceBarrier barrier;

    LocalInterviewController(@Value("${server.address:}") String address, JdbcTemplate db, InterviewSessions interviews,
            InterviewReports reports, RealtimeSessionService sessions, RealtimeAuthorization auth,
            RealtimeGrantConsumption grants, ForgetSourceBarrier barrier) {
        if (!List.of("127.0.0.1", "::1").contains(address))
            throw new IllegalStateException("local-interview requires a loopback server.address");
        this.db = db;
        this.interviews = interviews;
        this.reports = reports;
        this.sessions = sessions;
        this.auth = auth;
        this.grants = grants;
        this.barrier = barrier;
    }

    record Start(@NotBlank String accountId, @NotNull UUID requestId, @Positive long resumeVersion,
                 @Positive Long jobVersion, @Size(max=150) String directionId, @Pattern(regexp="PHONE|VIDEO") @NotNull String mode) {}
    record Open(UUID id, String grant) {}
    record Owner(@NotBlank String accountId) {}
    record Session(@Positive long accountId, @NotNull UUID sessionId, @Pattern(regexp="PHONE|VIDEO") String mode,
                   LocalCallLighting lighting, LocalCallFraming framing) {
        Session(long account, UUID id) { this(account,id,null,null,null); }
    }
    record Turn(@Positive long accountId, @NotNull UUID sessionId, @Min(1) @Max(2) int ordinal, @Min(1) @Max(160000) int samples) {}
    record Prompt(String question) {}

    private void owner(AccountPrincipal account, String supplied) {
        if (!Long.toString(account.accountId()).equals(supplied)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
    private void local(long owner, UUID id) {
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM realtime_sessions WHERE id=? AND account_id=?
                    AND local_synthetic AND purpose='INTERVIEW' AND mode IN ('PHONE','VIDEO'))
                """, Boolean.class, id, owner))) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
    private void authenticate(String service, String grant, long owner, UUID session) {
        if (!auth.serviceCredential(service) || grant == null || !auth.verify(grant, owner, session))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        local(owner, session);
    }
    private void requireMode(Session event, String storedMode) {
        String requested = event.mode()==null ? "PHONE" : event.mode();
        if (!storedMode.equals(requested) || ("VIDEO".equals(storedMode) != (event.lighting()!=null))
                || ("PHONE".equals(storedMode) && event.framing()!=null)) throw conflict();
    }
    private ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "面试仍在进行或会话已变更，请查看面经和积分记录。");
    }

    @PostMapping("/api/realtime/local-interviews")
    @Transactional
    public Open start(@AuthenticationPrincipal AccountPrincipal principal, @Valid @RequestBody Start input) {
        owner(principal, input.accountId());
        auth.requireConfigured();
        long owner = principal.accountId();
        barrier.lock(owner);
        String request = "local-interview:" + input.requestId();
        sessions.lockStartRequest(request);
        var previous = db.queryForList("SELECT id FROM realtime_sessions WHERE start_request=?",UUID.class,request);
        if (!previous.isEmpty()) local(owner,previous.getFirst());
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM realtime_sessions WHERE account_id=? AND local_synthetic
                    AND purpose='INTERVIEW' AND status='ACTIVE' AND start_request<>?)
                """,Boolean.class,owner,request))) throw conflict();
        var session = interviews.start(owner,input.mode(),request,input.resumeVersion(),input.jobVersion(),input.directionId());
        if (!session.status().equals("ACTIVE")) throw conflict();
        if (previous.isEmpty()) db.update("UPDATE realtime_sessions SET local_synthetic=true WHERE id=?",session.id());
        return new Open(session.id(), auth.issue(owner,session.id()));
    }

    @PostMapping("/api/realtime/local-interviews/{id}/cancel")
    @Transactional
    public RealtimeSessionService.SessionView cancel(@AuthenticationPrincipal AccountPrincipal principal, @PathVariable UUID id,
                                                     @Valid @RequestBody Owner input) {
        owner(principal,input.accountId());
        local(principal.accountId(),id);
        return sessions.abortBeforeProvider(principal.accountId(),id);
    }

    @PostMapping("/api/internal/realtime/local-interviews/admit")
    @Transactional
    public Prompt admit(@RequestHeader("X-Realtime-Service") String service, @RequestHeader("X-Realtime-Grant") String grant,
                        @Valid @RequestBody Session event) {
        authenticate(service,grant,event.accountId(),event.sessionId());
        var context = interviews.context(event.accountId(),event.sessionId());
        requireMode(event,sessions.get(event.accountId(),event.sessionId()).mode());
        if (Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM realtime_consumed_grants WHERE session_id=?)",
                Boolean.class,event.sessionId()))) throw conflict();
        grants.consume(event.accountId(),event.sessionId(),grant);
        if (event.lighting()!=null) {
            db.update("UPDATE realtime_sessions SET local_video_framing=?,local_interview_lighting=? WHERE id=?",
                    LocalCallFraming.assessedOrUnknown(event.framing()).name(),event.lighting().name(),event.sessionId());
        }
        return new Prompt(firstQuestion(context));
    }

    @PostMapping("/api/internal/realtime/local-interviews/turn")
    @Transactional
    public Prompt turn(@RequestHeader("X-Realtime-Service") String service, @RequestHeader("X-Realtime-Grant") String grant,
                       @Valid @RequestBody Turn event) {
        authenticate(service,grant,event.accountId(),event.sessionId());
        grants.requireAdmitted(event.accountId(),event.sessionId(),grant);
        var session = sessions.heartbeat(event.accountId(),event.sessionId());
        String category = event.ordinal()==1 ? (event.samples()<48000 ? "SHORT" : "EXTENDED") : session.summary();
        if (event.ordinal()==2 && category.isEmpty()) throw conflict();
        sessions.checkpoint(event.accountId(),event.sessionId(),event.ordinal(),category);
        return new Prompt(event.ordinal()==1 ? followUp(category) : "");
    }

    private String target(InterviewSessions.Context context) {
        String target = context.jobTitle() == null ? context.directionTitle() : context.jobTitle();
        return target.substring(0,target.offsetByCodePoints(0, Math.min(100,target.codePointCount(0,target.length()))));
    }
    private String firstQuestion(InterviewSessions.Context context) {
        return "针对“" + target(context) + "”，请从第 " + context.resumeVersion() + " 版简历中选一件事，说明你的贡献。";
    }
    private String followUp(String category) {
        return "SHORT".equals(category) ? "追问：请补充一个你亲自做出的决定，并说明理由。"
                : "追问：请选出刚才提到的一项工作，说明你如何检查结果。";
    }

    @PostMapping("/api/internal/realtime/local-interviews/complete")
    @Transactional
    public InterviewReports.Report complete(@RequestHeader("X-Realtime-Service") String service, @RequestHeader("X-Realtime-Grant") String grant,
                                            @Valid @RequestBody Session event) {
        long owner = event.accountId();
        UUID id = event.sessionId();
        authenticate(service,grant,owner,id);
        grants.requireAdmitted(owner,id,grant);
        barrier.lock(owner);
        var session = sessions.get(owner,id);
        requireMode(event,session.mode());
        if ("COMPLETED".equals(session.status())) return reports.get(owner,id);
        var context = interviews.context(owner,id);
        session = sessions.get(owner,id);
        if (session.revision()!=2) throw conflict();
        String request = "local-interview:" + id;
        sessions.finish(owner,id,request);
        var topics = List.of(new InterviewReports.Topic(firstQuestion(context),"已收到第一段口头回答，内容未经语义评估。",
                        "复习时可以列出个人职责、采取的行动和结果。"),
                new InterviewReports.Topic(followUp(session.summary()),"已收到追问回答，内容未经语义评估。",
                        "下次练习时可说明判断依据，并给出可核验的例子。"));
        String summary="本地合成电话练习已完成两轮。肩部构图未评估。以下为复习建议，能力仍待验证。";
        if ("VIDEO".equals(session.mode())) {
            String advice=db.queryForObject("""
                    SELECT local_interview_lighting,local_video_framing FROM realtime_sessions WHERE id=?
                    """,(row,n)->{
                String lighting=row.getString(1), framing=row.getString(2);
                String lightAdvice=lighting==null ? "照明未评估。" : LocalCallLighting.valueOf(lighting).suggestion();
                return lightAdvice+(framing==null ? LocalCallFraming.UNASSESSED : LocalCallFraming.valueOf(framing)).suggestion();
            },id);
            summary="本地合成视频练习已完成两轮。" + advice;
        }
        return reports.complete(owner,id,request,new InterviewReports.Input(target(context),summary,topics));
    }

    @Scheduled(fixedDelay=60000,initialDelay=60000)
    @Transactional
    public void releaseAbandoned() {
        var rows = db.query("""
                SELECT account_id,id FROM realtime_sessions WHERE local_synthetic AND purpose='INTERVIEW'
                    AND status='ACTIVE' AND created_at<now()-interval '6 minutes'
                ORDER BY created_at LIMIT 50 FOR UPDATE SKIP LOCKED
                """,(r,n)->new Session(r.getLong(1),r.getObject(2,UUID.class)));
        for (var row : rows) sessions.abortBeforeProvider(row.accountId(),row.sessionId());
    }
}
