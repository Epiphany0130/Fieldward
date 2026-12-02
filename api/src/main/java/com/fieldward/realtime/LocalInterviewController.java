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
    private static final String FIXTURE = "MIMO_FIXTURE";
    private static final String PROJECT = "虚构练习：用 Spring Boot 实现订单查询与创建接口，练习参数校验和数据库索引。";
    private final tools.jackson.databind.json.JsonMapper json;
    private final boolean fixtures;
    private final JdbcTemplate db;
    private final InterviewSessions interviews;
    private final InterviewReports reports;
    private final RealtimeSessionService sessions;
    private final RealtimeAuthorization auth;
    private final RealtimeGrantConsumption grants;
    private final ForgetSourceBarrier barrier;

    LocalInterviewController(@Value("${server.address:}") String address, JdbcTemplate db, InterviewSessions interviews,
            InterviewReports reports, RealtimeSessionService sessions, RealtimeAuthorization auth,
            RealtimeGrantConsumption grants, ForgetSourceBarrier barrier,
            @Value("${fieldward.realtime.interview-fixtures:false}") boolean fixtures, tools.jackson.databind.json.JsonMapper json) {
        this.json = json;
        this.fixtures = fixtures;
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
                   LocalCallLighting lighting, LocalCallFraming framing, @Size(min=2,max=2) List<InterviewReports.Topic> topics) {
        Session(long account, UUID id) { this(account,id,null,null,null,null); }
    }
    record Turn(@Positive long accountId, @NotNull UUID sessionId, @Min(1) @Max(2) int ordinal, @Min(1) @Max(160000) int samples) {}
    record Prompt(String question) {}
    record FixtureContext(String project, String target) {}
    record FixtureTurn(@Positive long accountId, @NotNull UUID sessionId, @Min(1) @Max(2) int ordinal) {}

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
        return cancelLocal(principal.accountId(),id);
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
        if (FIXTURE.equals(session.summary())) throw conflict();
        String category = event.ordinal()==1 ? (event.samples()<48000 ? "SHORT" : "EXTENDED") : session.summary();
        if (event.ordinal()==2 && category.isEmpty()) throw conflict();
        sessions.checkpoint(event.accountId(),event.sessionId(),event.ordinal(),category);
        return new Prompt(event.ordinal()==1 ? followUp(category) : "");
    }

    @PostMapping("/api/internal/realtime/local-interviews/fixture-admit")
    @Transactional
    public FixtureContext fixtureAdmit(@RequestHeader("X-Realtime-Service") String service, @RequestHeader("X-Realtime-Grant") String grant,
                                       @Valid @RequestBody Session event) {
        if (!fixtures) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        authenticate(service,grant,event.accountId(),event.sessionId());
        var context=interviews.context(event.accountId(),event.sessionId());
        String target;
        if (context.jobVersion()==null && "java-backend".equals(context.directionId())) target="java-backend";
        else if ("后端实习合成岗位".equals(context.jobTitle()) && "Java and SQL".equals(context.jobRequirements())) target="backend-job";
        else throw conflict();
        boolean approved=false;
        try {
            var experiences=json.readTree(context.resume()).path("experiences");
            if (experiences.isArray()) for (var experience : experiences) {
                if ("PROJECT".equals(experience.path("type").asString("")) && PROJECT.equals(experience.path("context").asString(""))) approved=true;
            }
        } catch (tools.jackson.core.JacksonException invalidDocument) { throw conflict(); }
        if (!approved) throw conflict();
        admit(service,grant,event);
        db.update("UPDATE realtime_sessions SET summary=? WHERE id=?",FIXTURE,event.sessionId());
        return new FixtureContext("order-service",target);
    }

    private void requireFixture(String service,String grant,long owner,UUID id) {
        if (!fixtures) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        authenticate(service,grant,owner,id);
        grants.requireAdmitted(owner,id,grant);
        if (!FIXTURE.equals(sessions.heartbeat(owner,id).summary())) throw conflict();
    }

    @PostMapping("/api/internal/realtime/local-interviews/fixture-permit")
    @Transactional
    public java.util.Map<String, Boolean> fixturePermit(@RequestHeader("X-Realtime-Service") String service, @RequestHeader("X-Realtime-Grant") String grant,
                                                        @Valid @RequestBody Session event) {
        requireFixture(service,grant,event.accountId(),event.sessionId());
        sessions.markProviderStarted(event.accountId(),event.sessionId());
        return java.util.Map.of("started",true);
    }

    @PostMapping("/api/internal/realtime/local-interviews/fixture-turn")
    @Transactional
    public Prompt fixtureTurn(@RequestHeader("X-Realtime-Service") String service, @RequestHeader("X-Realtime-Grant") String grant,
                              @Valid @RequestBody FixtureTurn event) {
        requireFixture(service,grant,event.accountId(),event.sessionId());
        sessions.checkpoint(event.accountId(),event.sessionId(),event.ordinal(),FIXTURE);
        return new Prompt("");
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
        boolean semantic=FIXTURE.equals(session.summary());
        if (semantic ? event.topics()==null || event.topics().size()!=2 : event.topics()!=null) throw conflict();
        String request = "local-interview:" + id;
        sessions.finish(owner,id,request);
        var topics = semantic ? event.topics() : List.of(new InterviewReports.Topic(firstQuestion(context),"已收到第一段口头回答，内容未经语义评估。",
                        "复习时可以列出个人职责、采取的行动和结果。"),
                new InterviewReports.Topic(followUp(session.summary()),"已收到追问回答，内容未经语义评估。",
                        "下次练习时可说明判断依据，并给出可核验的例子。"));
        boolean video="VIDEO".equals(session.mode());
        String summary;
        if (semantic) {
            long grounded=topics.stream().filter(t -> t!=null && !"本轮没有可核验的回答要点。".equals(t.answerHighlights())).count();
            summary="本次 MiMo 合成面试共两题，其中 " + grounded + " 题已关联回答要点。";
        } else {
            summary=video ? "本地合成视频练习已完成两轮。" : "本地合成电话练习已完成两轮。肩部构图未评估。以下为复习建议，能力仍待验证。";
        }
        if (video) {
            String advice=db.queryForObject("""
                    SELECT local_interview_lighting,local_video_framing FROM realtime_sessions WHERE id=?
                    """,(row,n)->{
                String lighting=row.getString(1), framing=row.getString(2);
                String lightAdvice=lighting==null ? "照明未评估。" : LocalCallLighting.valueOf(lighting).suggestion();
                return lightAdvice+(framing==null ? LocalCallFraming.UNASSESSED : LocalCallFraming.valueOf(framing)).suggestion();
            },id);
            summary+=advice;
        }
        return reports.complete(owner,id,request,new InterviewReports.Input(target(context),summary,topics));
    }

    private RealtimeSessionService.SessionView cancelLocal(long owner, UUID id) {
        // Once a supplier request may have been sent, leave the reservation available for reconciliation.
        int paused=db.update("""
                UPDATE realtime_sessions s SET status='PAUSED',updated_at=now()
                WHERE s.id=? AND s.account_id=? AND s.status='ACTIVE' AND s.summary=?
                AND EXISTS (SELECT 1 FROM realtime_provider_gate g WHERE g.session_id=s.id AND g.segment=s.segment AND g.state='STARTED')
                """, id,owner,FIXTURE);
        if (paused==1 || "PAUSED".equals(sessions.get(owner,id).status())) return sessions.get(owner,id);
        return sessions.abortBeforeProvider(owner,id);
    }

    @Scheduled(fixedDelay=60000,initialDelay=60000)
    @Transactional
    public void releaseAbandoned() {
        var rows = db.query("""
                SELECT account_id,id FROM realtime_sessions WHERE local_synthetic AND purpose='INTERVIEW'
                    AND status='ACTIVE' AND created_at<now()-interval '6 minutes'
                ORDER BY created_at LIMIT 50 FOR UPDATE SKIP LOCKED
                """,(r,n)->new Session(r.getLong(1),r.getObject(2,UUID.class)));
        for (var row : rows) cancelLocal(row.accountId(),row.sessionId());
    }
}
