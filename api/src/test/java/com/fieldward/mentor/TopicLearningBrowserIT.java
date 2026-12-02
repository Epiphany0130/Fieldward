package com.fieldward.mentor;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.ActiveProfiles;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("local-learning")
class TopicLearningBrowserIT extends BrowserJourneyFixture {
    @Test void mobileTextPhoneAndVideoUseTheSameTopicAndLeaveOnlyLearningNotes() throws Exception {
        long owner = run("learning",null,null);
        org.mockito.Mockito.verify(model,org.mockito.Mockito.times(2)).completeJson(org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.argThat(data -> data instanceof java.util.Map<?,?> input && input.containsKey("recentTeaching")),
            org.mockito.ArgumentMatchers.anyInt(),org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any());
        assertThat(db.queryForObject("SELECT count(*) FROM realtime_sessions WHERE account_id=? AND purpose='LEARNING' AND summary<>''",Integer.class,owner)).isZero();
        assertThat(db.queryForList("SELECT mode FROM realtime_sessions WHERE account_id=? AND purpose='LEARNING' AND status='COMPLETED' ORDER BY mode",String.class,owner))
            .containsExactly("PHONE","VIDEO");
        assertThat(db.queryForList("""
                SELECT r.status FROM credit_reservations r JOIN realtime_sessions s ON r.request_id='realtime:' || s.id || ':0'
                WHERE s.account_id=? AND s.purpose='LEARNING' AND r.stage='FREE' ORDER BY r.status
                """,String.class,owner)).containsExactly("RELEASED","SETTLED","SETTLED");
        assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=? AND source_type='LEARNING'",Integer.class,owner)).isZero();
        assertThat(db.queryForObject("""
                SELECT count(*) FROM mentor_turns t JOIN learning_topic_chats l USING (conversation_id,side_chat_id)
                JOIN mentor_main_conversations c ON c.id=t.conversation_id WHERE c.account_id=? AND l.capability_id='sql'
                AND t.mentor_reply LIKE '学习要点%' AND length(t.mentor_reply)<220
                """,Integer.class,owner)).isEqualTo(2);
    }
}
