package com.fieldward.mentor;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Final feedback and concise answer highlights only; realtime transcripts and media are not accepted. */
@Service
public class InterviewReports {
    private final JdbcTemplate db;
    private final MentorTurnMapper turns;
    private final JsonMapper json;
    private final CapabilityService capabilities;
    InterviewReports(JdbcTemplate db, MentorTurnMapper turns, JsonMapper json, CapabilityService capabilities) { this.db=db; this.turns=turns; this.json=json; this.capabilities=capabilities; }
    public record Topic(String question, String answerHighlights, String feedback) {}
    public record Finding(String capabilityId, String outcome, int topicIndex) {}
    public record Input(String target, String summary, List<Topic> topics, List<Finding> findings) {
        public Input(String target, String summary, List<Topic> topics) { this(target, summary, topics, null); }
    }
    public record Report(UUID sessionId, String target, String summary, List<Topic> topics) {}
    private ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND, "面经不存在"); }
    private ResponseStatusException conflict() { return new ResponseStatusException(HttpStatus.CONFLICT, "面经已存在或会话未完成"); }
    private boolean valid(String text, int max) { return text != null && !text.isBlank() && text.length() <= max && text.indexOf(0) < 0; }
    @Transactional
    public Report complete(long account, UUID session, String request, Input input) {
        if (!valid(request,150) || input==null || !valid(input.target(),200) || !valid(input.summary(),2000) || input.topics()==null || input.topics().isEmpty() || input.topics().size()>50 || input.topics().stream().anyMatch(t -> t==null || !valid(t.question(),500) || !valid(t.answerHighlights(),500) || !valid(t.feedback(),500))) throw new IllegalArgumentException("invalid interview report");
        List<Finding> findings = input.findings()==null ? List.of() : input.findings();
        if (findings.size()>100 || findings.stream().anyMatch(f -> f==null || !valid(f.capabilityId(),200) || f.outcome()==null || !java.util.Set.of("PASSED","NEEDS_PRACTICE","PENDING").contains(f.outcome()) || f.topicIndex()<0 || f.topicIndex()>=input.topics().size()) || findings.stream().map(Finding::capabilityId).distinct().count()!=findings.size()) throw new IllegalArgumentException("invalid interview findings");
        var rows=db.query("SELECT purpose,status FROM realtime_sessions WHERE id=? AND account_id=? FOR UPDATE",(r,n)->new String[]{r.getString(1),r.getString(2)},session,account);
        if (rows.isEmpty()) throw missing();
        var report=new Report(session,input.target(),input.summary(),List.copyOf(input.topics()));
        var existing=db.query("SELECT request_id,report::text,findings::text FROM interview_reports WHERE session_id=? AND account_id=?",(r,n)->new String[]{r.getString(1),r.getString(2),r.getString(3)},session,account);
        if (!existing.isEmpty()) {
            if (!request.equals(existing.getFirst()[0]) || !json.readTree(existing.getFirst()[1]).equals(json.valueToTree(report)) || !json.readTree(existing.getFirst()[2]).equals(json.valueToTree(findings))) throw conflict();
            return get(account,session);
        }
        if (!"INTERVIEW".equals(rows.getFirst()[0]) || !"COMPLETED".equals(rows.getFirst()[1])) throw conflict();
        for (var finding : findings) {
            if (!Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS (SELECT 1 FROM career_capabilities WHERE id=?)", Boolean.class, finding.capabilityId()))) throw new IllegalArgumentException("unknown interview capability");
            capabilities.recordEvidence(account, finding.capabilityId(), new CapabilityService.EvidenceInput("INTERVIEW", session.toString(), finding.outcome()));
        }
        db.update("INSERT INTO interview_reports(session_id,account_id,request_id,report,findings) VALUES (?,?,?,CAST(? AS jsonb),CAST(? AS jsonb))",session,account,request,json.writeValueAsString(report),json.writeValueAsString(findings));
        return report;
    }
    @Transactional(readOnly=true)
    public Report get(long account, UUID session) {
        return db.query("SELECT report::text FROM interview_reports WHERE account_id=? AND session_id=?",(r,n)->json.readValue(r.getString(1),Report.class),account,session).stream().findFirst().orElseThrow(this::missing);
    }
    @Transactional(readOnly=true)
    public List<Report> list(long account) {
        return db.query("SELECT report::text FROM interview_reports WHERE account_id=? ORDER BY created_at DESC, session_id",(r,n)->json.readValue(r.getString(1),Report.class),account);
    }
    @Transactional
    public MentorTurnMapper.Side openTopic(long account, UUID session, int index) {
        var report=get(account,session);
        if (index<0 || index>=report.topics().size()) throw missing();
        Long conversation=turns.lockConversation(account);
        if (conversation==null) throw missing();
        var existing=db.query("SELECT s.id::text,s.title FROM interview_topic_chats t JOIN mentor_side_chats s ON s.id=t.side_chat_id WHERE t.session_id=? AND t.topic_index=? AND s.conversation_id=?",(r,n)->new MentorTurnMapper.Side(r.getString(1),r.getString(2),null),session,index,conversation);
        if (!existing.isEmpty()) return existing.getFirst();
        var topic=report.topics().get(index);
        String question = topic.question();
        int end = question.offsetByCodePoints(0, Math.min(40, question.codePointCount(0, question.length())));
        String title = "面经复习：" + question.substring(0, end);
        long side=db.queryForObject("WITH next_id AS (SELECT nextval(pg_get_serial_sequence('mentor_side_chats','id')) AS id) INSERT INTO mentor_side_chats(id,conversation_id,title) OVERRIDING SYSTEM VALUE SELECT id,?,? || ' · ' || id FROM next_id RETURNING id", Long.class,conversation,title);
        title += " · " + side;
        db.update("INSERT INTO interview_topic_chats(session_id,topic_index,side_chat_id) VALUES (?,?,?)",session,index,side);
        turns.logSideTurn(conversation,side,null,"我们来复习「"+topic.question()+"」。你想先从哪里开始？");
        return new MentorTurnMapper.Side(Long.toString(side),title,null);
    }
    record Context(UUID sessionId, String text) {}
    @Transactional(readOnly=true)
    Context context(long conversation, Long side) {
        if (side == null) return null;
        return db.query("SELECT r.session_id,r.report::text,t.topic_index FROM interview_topic_chats t JOIN interview_reports r ON r.session_id=t.session_id JOIN mentor_side_chats s ON s.id=t.side_chat_id JOIN mentor_main_conversations c ON c.id=s.conversation_id AND c.account_id=r.account_id WHERE s.conversation_id=? AND t.side_chat_id=?", (r,n)-> {
            var topic=json.readValue(r.getString(2),Report.class).topics().get(r.getInt(3));
            return new Context(r.getObject(1, UUID.class), "面经题目："+topic.question()+"；回答要点："+topic.answerHighlights()+"；反馈："+topic.feedback());
        }, conversation, side).stream().findFirst().orElse(null);
    }
}
