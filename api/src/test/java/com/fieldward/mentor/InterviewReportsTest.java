package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import static org.assertj.core.api.Assertions.*;

class InterviewReportsTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired InterviewReports reports;
    @Autowired MentorTurns turns;
    @Test @Transactional void reportsAndTopicChatsArePrivateAndIdempotent() {
        long owner=account("interview-owner"), other=account("interview-other");
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", owner);
        db.update("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1)", owner);
        UUID session=UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'INTERVIEW','PHONE','COMPLETED')",session,owner,session.toString());
        var input=new InterviewReports.Input("Java 后端", "继续练习", List.of(new InterviewReports.Topic("SQL 查询", "能解释索引", "优化查询")));
        var report=reports.complete(owner,session,"finish",input);
        assertThat(reports.complete(owner,session,"finish",input)).isEqualTo(report);
        assertThatThrownBy(() -> reports.complete(owner,session,"different",input)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThatThrownBy(() -> reports.get(other,session)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        var side=reports.openTopic(owner,session,0);
        assertThat(reports.openTopic(owner,session,0)).isEqualTo(side);
        assertThatThrownBy(() -> reports.openTopic(other,session,0)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        long conversation = db.queryForObject("SELECT id FROM mentor_main_conversations WHERE account_id=?", Long.class, owner);
        assertThat(reports.context(conversation, Long.parseLong(side.id())).text()).contains("能解释索引", "优化查询");
        db.update("UPDATE mentor_main_conversations SET career_onboarding_required=false WHERE id=?", conversation);
        var turn = turns.claim(owner, Long.parseLong(side.id()), UUID.randomUUID().toString(), "如何优化？", true);
        assertThat(turns.context(turn).messages().toString()).contains("能解释索引");
        assertThat(db.queryForObject("SELECT count(*) FROM mentor_generation_sources WHERE turn_id=? AND source_type='INTERVIEW' AND source_id=?", Integer.class, turn.id(), session.toString())).isEqualTo(1);
        assertThat(reports.context(-1, Long.parseLong(side.id()))).isNull();
        UUID second=UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'INTERVIEW','VIDEO','COMPLETED')",second,owner,second.toString());
        String longQuestion = "题".repeat(500);
        reports.complete(owner,second,"finish",new InterviewReports.Input("目标","反馈",List.of(new InterviewReports.Topic(longQuestion,"要点","建议"),new InterviewReports.Topic("SQL 查询","要点","建议"))));
        var longSide=reports.openTopic(owner,second,0);
        assertThat(longSide.title().length()).isLessThanOrEqualTo(80);
        assertThat(reports.context(conversation, Long.parseLong(longSide.id())).text()).contains(longQuestion);
        assertThat(reports.openTopic(owner,second,1).id()).isNotEqualTo(side.id());
        assertThatThrownBy(() -> reports.complete(other,session,"finish",input)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }
    @Test @Transactional void topicTitleKeepsSupplementaryUnicodeIntact() {
        long owner=account("interview-unicode");
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", owner);
        db.update("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1)", owner);
        UUID session=UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'INTERVIEW','PHONE','COMPLETED')",session,owner,session.toString());
        String question="题".repeat(39)+"😀"+"更多内容";
        reports.complete(owner,session,"finish",new InterviewReports.Input("目标","反馈",List.of(new InterviewReports.Topic(question,"要点","建议"))));
        var topic=reports.openTopic(owner,session,0);
        assertThat(topic.title()).contains("😀");
        assertThat(reports.openTopic(owner,session,0)).isEqualTo(topic);
    }
    private long account(String name) { return db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?, 'fixture','STUDENT') RETURNING id",Long.class,name+"@test.invalid",name); }
}
