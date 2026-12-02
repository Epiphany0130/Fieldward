package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;

class DirectionChatTest extends PostgresIntegrationTest {
    @Autowired MentorTurns turns;
    @Autowired DirectionChangeService changes;
    @Autowired JdbcTemplate db;

    @Test void studentIntentInMainChatProposesWithoutChangingAndConfirmationIsIdempotent() {
        long owner = student();
        var ordinary = turns.claim(owner, null, UUID.randomUUID().toString(), "你建议我换到大数据开发吗？", true);
        assertThat(turns.completeApplicationMessage(ordinary)).isNull();
        turns.interrupt(ordinary);
        var request = UUID.randomUUID().toString();
        var turn = turns.claim(owner, null, request, "我想从 Java 后端开发转到大数据开发。", false);
        assertThat(turn.mentorReply()).contains("大数据开发", "SQL", "共同", "新增", "移除");
        var action = turns.view(turn).directionChange();
        var id = action.id();
        assertThat(action.status()).isEqualTo("PENDING");
        assertThat(current(owner)).isEqualTo("java-backend");
        assertThat(turns.claim(owner,null,request,turn.studentMessage(),false).id()).isEqualTo(turn.id());
        assertThat(db.queryForObject("SELECT count(*) FROM direction_change_proposals WHERE account_id=?",Integer.class,owner)).isOne();
        assertThatThrownBy(() -> changes.confirmDirectionChange(student(),id)).isInstanceOf(ResponseStatusException.class);
        changes.confirmDirectionChange(owner,id);
        changes.confirmDirectionChange(owner,id);
        assertThat(current(owner)).isEqualTo("data-engineering");
        assertThat(db.queryForObject("SELECT count(*) FROM career_assessments WHERE account_id=?",Integer.class,owner)).isEqualTo(2);
        assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=? AND capability_id='sql' AND outcome='PASSED'",Integer.class,owner)).isOne();
    }

    @Test void ambiguousAndSideMessagesKeepControlWithStudentAndCancelledProposalsCannotBeUsed() {
        long owner = student();
        var unclear = turns.claim(owner,null,UUID.randomUUID().toString(),"我想换个方向。",false);
        assertThat(unclear.mentorReply()).contains("你想换到哪个职业方向","大数据开发");
        assertThat(turns.view(unclear).directionChange()).isNull();
        long side = Long.parseLong(turns.createSide(owner,"学习").id());
        var aside = turns.claim(owner,side,UUID.randomUUID().toString(),"我想换到大数据开发。",true);
        assertThat(aside.status()).isEqualTo(MentorTurnMapper.Status.STREAMING);
        turns.interrupt(aside);
        var old = turns.claim(owner,null,UUID.randomUUID().toString(),"我想换到大数据开发。",false);
        UUID oldId = turns.view(old).directionChange().id();
        var latest = turns.claim(owner,null,UUID.randomUUID().toString(),"请切换到软件测试与自动化",false);
        UUID latestId = turns.view(latest).directionChange().id();
        assertThatThrownBy(() -> changes.confirmDirectionChange(owner,oldId)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> changes.cancel(student(),latestId)).isInstanceOf(ResponseStatusException.class);
        changes.cancel(owner,latestId);
        changes.cancel(owner,latestId);
        assertThat(turns.view(latest).directionChange().status()).isEqualTo("CANCELLED");
        assertThatThrownBy(() -> changes.confirmDirectionChange(owner,latestId)).isInstanceOf(ResponseStatusException.class);
        assertThat(current(owner)).isEqualTo("java-backend");
    }

    @Test @Transactional void dynamicCatalogTitleIsRecognizedAndChangedComparisonCannotBeConfirmed() {
        long owner = student();
        db.update("UPDATE career_directions SET title='平台数据架构' WHERE id='data-engineering'");
        var turn = turns.claim(owner,null,UUID.randomUUID().toString(),"我想转到平台数据架构",false);
        var action = turns.view(turn).directionChange();
        assertThat(turn.mentorReply()).contains("平台数据架构","SQL");
        db.update("UPDATE career_directions SET description='新说明' WHERE id='data-engineering'");
        assertThat(turns.view(turn).directionChange().status()).isEqualTo("STALE");
        assertThatThrownBy(() -> changes.confirmDirectionChange(owner,action.id())).isInstanceOf(ResponseStatusException.class);
        assertThat(current(owner)).isEqualTo("java-backend");
    }

    @Test void recognizesCommonSwitchPhrasingsAndKeepsQuestionsInOrdinaryChat() {
        long owner = student();
        for (String text : new String[]{"我想转做数据工程","我想把求职方向从Java后端开发换成数据工程"}) {
            var turn = turns.claim(owner,null,UUID.randomUUID().toString(),text,false);
            assertThat(turn.mentorReply()).contains("目标方向：大数据开发","SQL");
            assertThat(turns.view(turn).directionChange().status()).isEqualTo("PENDING");
            assertThat(current(owner)).isEqualTo("java-backend");
        }
        for (String text : new String[]{"如果换成数据工程会怎样","我想咨询要不要转做数据工程","我想换个聊天话题","我不想转做数据工程"}) {
            var turn = turns.claim(owner,null,UUID.randomUUID().toString(),text,true);
            assertThat(turn.status()).isEqualTo(MentorTurnMapper.Status.STREAMING);
            assertThat(turns.completeApplicationMessage(turn)).isNull();
            turns.interrupt(turn);
        }
        var multiple = turns.claim(owner,null,UUID.randomUUID().toString(),"我想换到前端或数据工程",false);
        assertThat(multiple.mentorReply()).contains("哪个职业方向","Web 前端开发","大数据开发");
        assertThat(turns.view(multiple).directionChange()).isNull();
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,owner)).isZero();
    }

    @Test @Transactional void adviceExplainsTradeoffForHighAndLowOverlapWithoutAssumingMastery() {
        long owner = student();
        db.update("INSERT INTO career_directions VALUES ('fixture-sql','专项 SQL','数据库查询','数据实习')");
        db.update("INSERT INTO career_route_versions(direction_id,version) VALUES ('fixture-sql',1)");
        db.update("INSERT INTO career_route_items(direction_id,version,position,capability_id,title,objective) VALUES ('fixture-sql',1,1,'sql','SQL','查询')");
        var high = changes.propose(owner,"fixture-sql");
        assertThat(high.advice()).contains("共 1 项","重合 1 项","新增 0 项","值得考虑");
        var low = changes.propose(owner,"web-frontend");
        assertThat(low.advice()).contains("重合 0 项","先试学","再决定");
        assertThat(current(owner)).isEqualTo("java-backend");
    }

    private String current(long owner) {
        return db.queryForObject("SELECT a.direction_id FROM career_targets t JOIN career_assessments a ON a.id=t.assessment_id WHERE t.account_id=?",String.class,owner);
    }
    private long student() {
        long owner = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'Test','x','STUDENT') RETURNING id",Long.class,UUID.randomUUID()+"@test.invalid");
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')",owner);
        db.update("INSERT INTO mentor_main_conversations(account_id,first_resume_version,career_onboarding_required) VALUES (?,1,false)",owner);
        long old = db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt) VALUES (?,1,'java-backend',?,'WAITING_TEXT',1) RETURNING id",Long.class,owner,"a".repeat(64));
        db.update("INSERT INTO career_targets(account_id,assessment_id) VALUES (?,?)",owner,old);
        db.update("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING','fixture','PASSED')",owner);
        return owner;
    }
}
