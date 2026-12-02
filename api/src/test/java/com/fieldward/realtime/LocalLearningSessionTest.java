package com.fieldward.realtime;

import com.fieldward.PostgresIntegrationTest;
import com.fieldward.account.AccountPrincipal;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@ActiveProfiles("local-learning")
@SpringBootTest(properties={"server.address=127.0.0.1","fieldward.realtime.secret=local-learning-tests-only-32-char-secret",
    "fieldward.jobs.lever-china-enabled=false", "fieldward.admin.email=", "fieldward.admin.password=", "fieldward.mentor.api-key="})
class LocalLearningSessionTest extends PostgresIntegrationTest {
    static final String SECRET="local-learning-tests-only-32-char-secret";
    @Autowired JdbcTemplate db;
    @Autowired tools.jackson.databind.json.JsonMapper json;
    @org.springframework.test.context.bean.override.mockito.MockitoBean com.fieldward.mentor.MentorModel model;
    private void teaching(String exercise,String check) throws Exception {
        when(model.available()).thenReturn(true);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenReturn(
            json.valueToTree(java.util.Map.of("exercise",exercise,"review",check)));
    }
    @Autowired LocalLearningController calls;
    @Autowired LearningCallRecovery recovery;
    record Student(AccountPrincipal principal,long owner,long side) {}
    Student student() {
        long owner=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'fixture','x','STUDENT') RETURNING id",Long.class,UUID.randomUUID()+"@test.invalid");
        db.update("INSERT INTO resume_versions(account_id,version,content) VALUES (?,1,'{}')",owner);
        long convo=db.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1) RETURNING id",Long.class,owner);
        long side=db.queryForObject("INSERT INTO mentor_side_chats(conversation_id,title) VALUES (?,'sql') RETURNING id",Long.class,convo);
        db.update("INSERT INTO learning_topic_chats VALUES (?,'sql',?)",convo,side);
        var principal=mock(AccountPrincipal.class);
        when(principal.accountId()).thenReturn(owner);
        return new Student(principal,owner,side);
    }
    @Test void accountBoundTopicSingleUseAdmissionAndAtomicLearningNote() throws Exception {
        teaching("SQL 中 COUNT(*) 统计什么？","NULL 所在的行也会被 COUNT(*) 统计。");
        var a=student(); var b=student();
        var input=new LocalLearningController.Start(""+a.owner(),UUID.randomUUID(),a.side(),"PHONE");
        assertThatThrownBy(()->calls.start(b.principal(),input)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(()->calls.start(b.principal(),new LocalLearningController.Start(""+b.owner(),UUID.randomUUID(),a.side(),"PHONE"))).isInstanceOf(ResponseStatusException.class);
        var open=calls.start(a.principal(),input);
        assertThat(calls.start(a.principal(),input).id()).isEqualTo(open.id());
        var event=new LocalLearningController.Session(a.owner(),open.id(),"PHONE");
        var turn=new LocalLearningController.Turn(a.owner(),open.id(),1,5000);
        assertThatThrownBy(()->calls.admit(SECRET,open.grant(),new LocalLearningController.Session(a.owner(),open.id(),"VIDEO"))).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(()->calls.admit(SECRET,open.grant(),new LocalLearningController.Session(b.owner(),open.id(),"PHONE"))).isInstanceOf(ResponseStatusException.class);
        assertThat(calls.admit(SECRET,open.grant(),event).question()).contains("SQL","COUNT(*)");
        assertThatThrownBy(()->calls.admit(SECRET,open.grant(),event)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(()->calls.complete(SECRET,open.grant(),event)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(()->calls.cancel(b.principal(),open.id(),new LocalLearningController.Owner(""+b.owner()))).isInstanceOf(ResponseStatusException.class);
        assertThat(calls.turn(SECRET,open.grant(),turn).question()).contains("对照","NULL");
        calls.turn(SECRET,open.grant(),turn);
        calls.complete(SECRET,open.grant(),event);
        calls.complete(SECRET,open.grant(),event);
        assertThat(db.queryForList("SELECT mentor_reply FROM mentor_turns WHERE side_chat_id=?",String.class,a.side())).singleElement().asString().startsWith("学习要点").contains("SQL");
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,a.owner())).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=?",Integer.class,a.owner())).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM mentor_turns WHERE side_chat_id=?",Integer.class,b.side())).isZero();
    }
    @Test void administratorAddedTopicUsesOnlyItsOwnTeachingAndOneMeteredTextCall() throws Exception {
        var a=student(); var b=student();
        String custom="custom-"+UUID.randomUUID();
        db.update("INSERT INTO career_capabilities(id,title) VALUES (?,'数据沿袭演练')",custom);
        db.update("UPDATE learning_topic_chats SET capability_id=? WHERE side_chat_id=?",custom,a.side());
        for (var who:java.util.List.of(a,b)) {
            db.update("""
                INSERT INTO mentor_turns(conversation_id,side_chat_id,request_id,student_message,mentor_reply,status,attempt)
                SELECT conversation_id,side_chat_id,gen_random_uuid(),'私有学生原文',?,'COMPLETED',1
                FROM learning_topic_chats WHERE side_chat_id=?
                """,who==a?"从下游指标反查一张源表。":"别的学生的教学",who.side());
        }
        teaching("请从订单汇总沿一条依赖找到源表。","自查订单源表和日期分区是否都能追溯。");
        var input=new LocalLearningController.Start(""+a.owner(),UUID.randomUUID(),a.side(),"PHONE");
        var open=calls.start(a.principal(),input);
        var event=new LocalLearningController.Session(a.owner(),open.id(),"PHONE");
        verify(model,never()).completeJson(anyString(),any(),anyInt(),any(),any());
        assertThat(calls.admit(SECRET,open.grant(),event).question()).contains("订单汇总");
        assertThatThrownBy(()->calls.admit(SECRET,open.grant(),event)).isInstanceOf(ResponseStatusException.class);
        var data=org.mockito.ArgumentCaptor.forClass(Object.class);
        var usage=org.mockito.ArgumentCaptor.forClass(com.fieldward.mentor.MentorModel.UsageContext.class);
        verify(model,times(1)).completeJson(anyString(),data.capture(),anyInt(),any(),usage.capture());
        assertThat(data.getValue().toString()).contains("数据沿袭","反查一张源表").doesNotContain("别的学生","私有学生原文");
        assertThat(usage.getValue().reservationId()).isEqualTo("realtime:"+open.id()+":0");
        calls.cancel(a.principal(),open.id(),new LocalLearningController.Owner(""+a.owner()));
        calls.cancel(a.principal(),open.id(),new LocalLearningController.Owner(""+a.owner()));
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,a.owner())).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM mentor_turns WHERE request_id=?",Integer.class,open.id())).isZero();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints={0,50})
    void offlineNeedsTextTeachingAndCanReuseTheSameThreadWithoutModelDispatch(int balance) throws Exception {
        var a=student();
        var input=new LocalLearningController.Start(""+a.owner(),UUID.randomUUID(),a.side(),"PHONE");
        assertThatThrownBy(()->calls.start(a.principal(),input)).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("还没有可以复习");
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=?",Integer.class,a.owner())).isZero();
        db.update("""
            INSERT INTO mentor_turns(conversation_id,side_chat_id,request_id,student_message,mentor_reply,status,attempt)
            SELECT conversation_id,side_chat_id,gen_random_uuid(),'怎样分组？','同一分组键对应同一汇总行。','COMPLETED',1
            FROM learning_topic_chats WHERE side_chat_id=?
            """,a.side());
        db.update("UPDATE credit_accounts SET balance=? WHERE account_id=?",balance,a.owner());
        var open=calls.start(a.principal(),input);
        var event=new LocalLearningController.Session(a.owner(),open.id(),"PHONE");
        assertThat(calls.admit(SECRET,open.grant(),event).question()).contains("同一分组键");
        calls.turn(SECRET,open.grant(),new LocalLearningController.Turn(a.owner(),open.id(),1,1000));
        calls.complete(SECRET,open.grant(),event);
        calls.complete(SECRET,open.grant(),event);
        verify(model,never()).completeJson(anyString(),any(),anyInt(),any(),any());
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=?",Integer.class,a.owner())).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,a.owner())).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM mentor_turns WHERE request_id=?",Integer.class,open.id())).isOne();
    }

    @Test void cancellingWhileTextIsGeneratedEndsMediaAndMetersTheTextOnce() throws Exception {
        var a=student();
        var entered=new java.util.concurrent.CountDownLatch(1);
        var finish=new java.util.concurrent.CountDownLatch(1);
        when(model.available()).thenReturn(true);
        when(model.completeJson(anyString(),any(),anyInt(),any(),any())).thenAnswer(call -> {
            entered.countDown();
            assertThat(finish.await(8,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            return json.valueToTree(java.util.Map.of("exercise","SQL 练习","review","核对行数"));
        });
        var open=calls.start(a.principal(),new LocalLearningController.Start(""+a.owner(),UUID.randomUUID(),a.side(),"PHONE"));
        var event=new LocalLearningController.Session(a.owner(),open.id(),"PHONE");
        try (var executor=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var pending=executor.submit(()->calls.admit(SECRET,open.grant(),event));
            try {
                assertThat(entered.await(8,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                calls.cancel(a.principal(),open.id(),new LocalLearningController.Owner(""+a.owner()));
            } finally { finish.countDown(); }
            assertThatThrownBy(pending::get).hasCauseInstanceOf(ResponseStatusException.class);
        }
        assertThat(db.queryForObject("SELECT status || summary FROM realtime_sessions WHERE id=?",String.class,open.id())).isEqualTo("PAUSED");
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,a.owner())).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM mentor_turns WHERE request_id=?",Integer.class,open.id())).isZero();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"ACTIVE,UNKNOWN,0,RELEASED", "PAUSED,UNKNOWN,0,RELEASED",
        "ACTIVE,ABSENT,0,RELEASED", "PAUSED,UNKNOWN,1,RELEASED", "PAUSED,KNOWN,0,RELEASED", "ACTIVE,KNOWN,1,SETTLED"})
    void expiresInterruptedDispatchOnceAndKeepsProviderHistory(String status,String usage,int answered,String expected) throws Exception {
        var a=student();
        when(model.available()).thenReturn(true);
        var open=calls.start(a.principal(),new LocalLearningController.Start(""+a.owner(),UUID.randomUUID(),a.side(),"PHONE"));
        String reservation="realtime:"+open.id()+":0";
        db.update("UPDATE realtime_provider_gate SET state='STARTED' WHERE session_id=?",open.id());
        db.update("UPDATE realtime_sessions SET status=?,revision=?,created_at=now()-interval '8 minutes',updated_at=now()-interval '7 minutes' WHERE id=?",status,answered,open.id());
        if (!usage.equals("ABSENT")) {
            db.update("""
                INSERT INTO ai_provider_calls(id,model,streaming,account_id,operation,request_id,reservation_id,usage_status,prompt_tokens,completion_tokens,total_tokens)
                VALUES (?, 'test', false, ?, 'learning_call', ?, ?, ?, ?, ?, ?)
                """,UUID.randomUUID(),a.owner(),open.id().toString(),reservation,usage,usage.equals("KNOWN")?4:null,
                    usage.equals("KNOWN")?3:null,usage.equals("KNOWN")?7:null);
        }
        try (var executor=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var one=executor.submit(recovery::recoverExpiredLearning);
            var two=executor.submit(recovery::recoverExpiredLearning);
            one.get();two.get();
        }
        recovery.recoverExpiredLearning();
        assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE request_id=?",String.class,reservation)).isEqualTo(expected);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,a.owner()))
            .isEqualTo(expected.equals("SETTLED")?1:0);
        assertThat(db.queryForList("SELECT usage_status FROM ai_provider_calls WHERE reservation_id=?",String.class,reservation))
            .isEqualTo(usage.equals("ABSENT")?java.util.List.of():java.util.List.of(usage));
        assertThat(db.queryForObject("SELECT count(*) FROM mentor_turns WHERE request_id=?",Integer.class,open.id())).isZero();
    }

    @Test void cleanupDuringValidGrantAllowsCompletionAndLostAcknowledgementRetry() throws Exception {
        var a=student(); teaching("讲解与练习","自查线索");
        var open=calls.start(a.principal(),new LocalLearningController.Start(""+a.owner(),UUID.randomUUID(),a.side(),"PHONE"));
        var event=new LocalLearningController.Session(a.owner(),open.id(),"PHONE");
        calls.admit(SECRET,open.grant(),event);
        calls.turn(SECRET,open.grant(),new LocalLearningController.Turn(a.owner(),open.id(),1,2000));
        db.update("UPDATE realtime_sessions SET created_at=now()-interval '8 minutes',updated_at=now()-interval '7 minutes' WHERE id=?",open.id());
        recovery.recoverExpiredLearning();
        calls.complete(SECRET,open.grant(),event); calls.complete(SECRET,open.grant(),event);
        assertThat(db.queryForObject("SELECT count(*) FROM mentor_turns WHERE request_id=?",Integer.class,open.id())).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'",Integer.class,a.owner())).isOne();
    }

}
