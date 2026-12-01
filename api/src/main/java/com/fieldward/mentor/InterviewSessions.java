package com.fieldward.mentor;

import com.fieldward.jobs.InterviewJobContext;
import com.fieldward.realtime.RealtimeSessionService;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Atomically binds an interview to the selected resume and a job or direction. */
@Service
public class InterviewSessions {
    private final RealtimeSessionService sessions;
    private final MentorResumeMapper resumes;
    private final InterviewJobContext jobs;
    private final JdbcTemplate db;
    private final ForgetSourceBarrier sourceBarrier;
    InterviewSessions(RealtimeSessionService sessions,MentorResumeMapper resumes,InterviewJobContext jobs,JdbcTemplate db,ForgetSourceBarrier sourceBarrier) {
        this.sessions=sessions; this.resumes=resumes; this.jobs=jobs; this.db=db; this.sourceBarrier=sourceBarrier;
    }
    public record Context(long resumeVersion,String resume,Long jobVersion,String jobTitle,String jobRequirements,String directionId,String directionTitle) {}
    private ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND,"面试资料不存在"); }
    private ResponseStatusException conflict() { return new ResponseStatusException(HttpStatus.CONFLICT,"面试目标或简历已变更"); }
    @Transactional
    public RealtimeSessionService.SessionView start(long account,String mode,String request,long resumeVersion,Long jobVersion,String direction) {
        if (resumeVersion<=0 || (jobVersion==null)==(direction==null || direction.isBlank())) throw new IllegalArgumentException("invalid interview target");
        sourceBarrier.lock(account);
        sessions.lockStartRequest(request);
        var locked=db.query("SELECT id FROM accounts WHERE id=? FOR UPDATE",(r,n)->r.getLong(1),account);
        if (locked.isEmpty()) throw missing();
        var existing=db.query("SELECT s.id,s.account_id,c.resume_version,c.job_version_id,c.direction_id FROM realtime_sessions s LEFT JOIN interview_session_context c ON c.session_id=s.id AND c.account_id=s.account_id WHERE s.start_request=?",(r,n)->new Object[]{r.getObject(1,UUID.class),r.getLong(2),r.getObject(3,Long.class),r.getObject(4,Long.class),r.getString(5)},request);
        if (!existing.isEmpty()) {
            var row=existing.getFirst();
            if (!java.util.Objects.equals(row[1],account) || !java.util.Objects.equals(row[2],resumeVersion) || !java.util.Objects.equals(row[3],jobVersion) || !java.util.Objects.equals(row[4],direction)) throw conflict();
            return sessions.start(account,"INTERVIEW",mode,request);
        }
        var conversation=db.query("SELECT id FROM mentor_main_conversations WHERE account_id=?",(r,n)->r.getLong(1),account).stream().findFirst().orElseThrow(this::missing);
        var resume=resumes.find(conversation,resumeVersion);
        if (resume==null || !resume.readable() || resume.body()==null || resume.body().isBlank()) throw conflict();
        if (jobVersion!=null) jobs.get(jobVersion,true);
        else if (!Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM career_directions WHERE id=?)",Boolean.class,direction))) throw missing();
        var session=sessions.start(account,"INTERVIEW",mode,request);
        db.update("INSERT INTO interview_session_context(session_id,account_id,resume_version,job_version_id,direction_id) VALUES (?,?,?,?,?)",session.id(),account,resumeVersion,jobVersion,direction);
        return session;
    }
    @Transactional
    public Context context(long account,UUID session) {
        // Forget takes this barrier before changing source material. Finish and this
        // read serialize on the session row, so no context is returned after finish.
        sourceBarrier.lock(account);
        var active=db.query("SELECT id FROM realtime_sessions WHERE id=? AND account_id=? AND purpose='INTERVIEW' AND status='ACTIVE' FOR UPDATE",(r,n)->r.getObject(1,UUID.class),session,account);
        if (active.isEmpty()) throw missing();
        var rows=db.query("SELECT c.resume_version,c.job_version_id,c.direction_id,m.id FROM interview_session_context c JOIN realtime_sessions s ON s.id=c.session_id AND s.account_id=c.account_id JOIN mentor_main_conversations m ON m.account_id=c.account_id WHERE c.session_id=? AND c.account_id=? AND s.purpose='INTERVIEW' AND s.status='ACTIVE'",(r,n)->new Object[]{r.getLong(1),r.getObject(2,Long.class),r.getString(3),r.getLong(4)},session,account);
        if (rows.isEmpty()) throw missing();
        var row=rows.getFirst(); var resume=resumes.find((long)row[3],(long)row[0]);
        if (resume==null || !resume.readable() || resume.body()==null || resume.body().isBlank()) throw missing();
        Long version=(Long)row[1]; String direction=(String)row[2];
        if (version!=null) { var job=jobs.get(version,false); return new Context((long)row[0],resume.body(),version,job.title(),job.requirements(),null,null); }
        var titles=db.query("SELECT title FROM career_directions WHERE id=?",(r,n)->r.getString(1),direction);
        if (titles.isEmpty()) throw missing();
        return new Context((long)row[0],resume.body(),null,null,null,direction,titles.getFirst());
    }
}
