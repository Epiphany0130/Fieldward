package com.fieldward.realtime;

import com.fieldward.account.AccountPrincipal;
import com.fieldward.mentor.ForgetSourceBarrier;
import com.fieldward.mentor.LearningService;
import com.fieldward.credits.CreditService;
import org.springframework.transaction.support.TransactionTemplate;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile("local-learning")
class LocalLearningController {
    private final JdbcTemplate db;
    private final RealtimeSessionService sessions;
    private final RealtimeAuthorization auth;
    private final RealtimeGrantConsumption grants;
    private final ForgetSourceBarrier barrier;
    private final LearningService learning;
    private final CreditService credits;
    private final TransactionTemplate tx;
    private final LearningCallRecovery recovery;

    LocalLearningController(@Value("${server.address:}") String address, JdbcTemplate db, RealtimeSessionService sessions,
                            RealtimeAuthorization auth, RealtimeGrantConsumption grants, ForgetSourceBarrier barrier,
                            LearningService learning, CreditService credits, TransactionTemplate tx, LearningCallRecovery recovery) {
        if (!Set.of("127.0.0.1","::1").contains(address)) throw new IllegalStateException("local-learning requires a loopback server.address");
        this.db=db;
        this.sessions=sessions;
        this.auth=auth;
        this.grants=grants;
        this.barrier=barrier;
        this.learning=learning;
        this.credits=credits;
        this.tx=tx;
        this.recovery=recovery;
    }
    record Start(@NotBlank String accountId, @NotNull UUID requestId, @Positive long sideId, @NotNull @Pattern(regexp="PHONE|VIDEO") String mode) {}
    record Open(UUID id,String grant) {}
    record Owner(@NotBlank String accountId) {}
    record Session(@Positive long accountId,@NotNull UUID sessionId,@NotNull @Pattern(regexp="PHONE|VIDEO") String mode) {}
    record Turn(@Positive long accountId,@NotNull UUID sessionId,@Min(1) @Max(1) int ordinal,@Min(1) @Max(160000) int samples) {}
    record Prompt(String question) {}
    record Saved(boolean saved) {}
    private ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND,"找不到当前账号的知识点讲练。"); }
    private ResponseStatusException conflict() { return new ResponseStatusException(HttpStatus.CONFLICT,"讲练状态已变更，请返回旁聊。"); }
    private void owner(AccountPrincipal principal,String supplied) {
        if (!Long.toString(principal.accountId()).equals(supplied)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
    private long boundSide(long owner,UUID id) {
        return db.query("""
            SELECT learning_side_id FROM realtime_sessions WHERE account_id=? AND id=? AND purpose='LEARNING'
            AND local_synthetic AND learning_side_id IS NOT NULL
            """,(r,n)->r.getLong(1),owner,id).stream().findFirst().orElseThrow(this::missing);
    }
    private void authenticate(String service,String grant,long owner,UUID id) {
        if (!auth.serviceCredential(service) || grant==null || !auth.verify(grant,owner,id))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }
    @PostMapping("/api/realtime/local-learning")
    @Transactional
    public Open start(@AuthenticationPrincipal AccountPrincipal principal,@Valid @RequestBody Start input) {
        owner(principal,input.accountId());
        long owner=principal.accountId();
        auth.requireConfigured();
        barrier.lock(owner);
        var context=learning.callContext(owner,input.sideId(),true);
        String request="local-learning:"+input.requestId();
        sessions.lockStartRequest(request);
        if (Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM realtime_sessions WHERE account_id=? AND purpose='LEARNING' AND status='ACTIVE' AND start_request<>?)
            """,Boolean.class,owner,request))) throw conflict();
        var session=sessions.startLearning(owner,input.mode(),request,context.generate());
        if (!session.status().equals("ACTIVE")) throw conflict();
        db.update("UPDATE realtime_sessions SET local_synthetic=true,learning_side_id=? WHERE id=? AND NOT local_synthetic",input.sideId(),session.id());
        if (boundSide(owner,session.id())!=input.sideId()) throw conflict();
        sessions.heartbeat(owner,session.id());
        return new Open(session.id(),auth.issue(owner,session.id()));
    }
    @PostMapping("/api/realtime/local-learning/{id}/cancel")
    @Transactional
    public void cancel(@AuthenticationPrincipal AccountPrincipal principal,@PathVariable UUID id,@Valid @RequestBody Owner input) {
        owner(principal,input.accountId());
        boundSide(principal.accountId(),id);
        recovery.endWithoutNote(principal.accountId(),id);
    }
    @PostMapping("/api/internal/realtime/local-learning/admit")
    public Prompt admit(@RequestHeader("X-Realtime-Service") String service,@RequestHeader("X-Realtime-Grant") String grant,@Valid @RequestBody Session event) {
        long owner=event.accountId(); UUID id=event.sessionId();
        authenticate(service,grant,owner,id);
        var context=tx.execute(status -> {
            long side=boundSide(owner,id);
            if (!sessions.heartbeat(owner,id).mode().equals(event.mode())) throw conflict();
            if (Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM realtime_consumed_grants WHERE session_id=?)",Boolean.class,id))) throw conflict();
            grants.consume(owner,id,grant);
            String reservation="realtime:"+id+":0";
            boolean reserved=Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM credit_reservations WHERE request_id=? AND account_id=? AND status='ACTIVE')
                """,Boolean.class,reservation,owner));
            var source=learning.callContext(owner,side,reserved);
            if (source.generate()) sessions.markProviderStarted(owner,id);
            else if (reserved) credits.releaseIfPresent(reservation);
            return source;
        });
        LearningService.CallLesson lesson;
        try {
            lesson=learning.prepareCall(owner,id,context);
        } catch (RuntimeException failure) {
            tx.executeWithoutResult(status -> {
                // As with a failed text learning question, no lesson was delivered.
                db.update("UPDATE realtime_sessions SET status='PAUSED',summary='' WHERE id=? AND account_id=?",id,owner);
                credits.releaseIfPresent("realtime:"+id+":0");
            });
            throw failure;
        }
        boolean active=Boolean.TRUE.equals(tx.execute(status -> {
            // An explicit cancellation may have arrived while the text model was running.
            int kept=db.update("UPDATE realtime_sessions SET summary=? WHERE id=? AND account_id=? AND status='ACTIVE'",lesson.review(),id,owner);
            if (context.generate()) credits.settleAi("realtime:"+id+":0");
            return kept==1;
        }));
        if (!active) throw conflict();
        return new Prompt("「"+context.title()+"」"+lesson.exercise());
    }
    @PostMapping("/api/internal/realtime/local-learning/turn")
    @Transactional
    public Prompt turn(@RequestHeader("X-Realtime-Service") String service,@RequestHeader("X-Realtime-Grant") String grant,@Valid @RequestBody Turn event) {
        long owner=event.accountId(); UUID id=event.sessionId();
        authenticate(service,grant,owner,id);
        boundSide(owner,id);
        grants.requireAdmitted(owner,id,grant);
        var session=sessions.heartbeat(owner,id);
        if (session.summary().isBlank()) throw conflict();
        sessions.checkpoint(owner,id,1,session.summary());
        return new Prompt("请对照示例自查。"+session.summary());
    }
    @PostMapping("/api/internal/realtime/local-learning/complete")
    @Transactional
    public Saved complete(@RequestHeader("X-Realtime-Service") String service,@RequestHeader("X-Realtime-Grant") String grant,@Valid @RequestBody Session event) {
        long owner=event.accountId(); UUID id=event.sessionId();
        authenticate(service,grant,owner,id);
        barrier.lock(owner);
        long side=boundSide(owner,id);
        grants.requireAdmitted(owner,id,grant);
        var session=sessions.get(owner,id);
        if (!session.mode().equals(event.mode()) || session.revision()!=1) throw conflict();
        if (session.status().equals("COMPLETED")) return new Saved(true);
        if (!session.status().equals("ACTIVE")) throw conflict();
        sessions.heartbeat(owner,id);
        sessions.finish(owner,id,"local-learning:"+id);
        int saved=db.update("""
            INSERT INTO mentor_turns(conversation_id,side_chat_id,request_id,student_message,mentor_reply,status,attempt)
            SELECT t.conversation_id,t.side_chat_id,?,'保存本次知识点讲练要点','学习要点 · ' || k.title || '。' || ?,'COMPLETED',1
            FROM learning_topic_chats t JOIN mentor_main_conversations c ON c.id=t.conversation_id
            JOIN career_capabilities k ON k.id=t.capability_id WHERE c.account_id=? AND t.side_chat_id=?
            """,id,session.summary(),owner,side);
        if (saved!=1) throw missing();
        db.update("UPDATE realtime_sessions SET summary='' WHERE id=?",id);
        return new Saved(true);
    }
}
