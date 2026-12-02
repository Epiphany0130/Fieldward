package com.fieldward.mentor;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/** Mobile Chrome main-chat acceptance, including education evidence created through the learning route. */
class DirectionChatBrowserIT extends BrowserJourneyFixture {
    @Test void studentComparesCancelsAndConfirmsInMainChat() throws Exception {
        job("合成数据实习","SQL");
        job("合成后端实习","SQL；Python");
        long owner = run("direction-chat",null,null);
        assertThat(db.queryForObject("SELECT a.direction_id FROM career_targets t JOIN career_assessments a ON a.id=t.assessment_id WHERE t.account_id=?",String.class,owner)).isEqualTo("data-engineering");
        assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=? AND capability_id='sql' AND source_type='LEARNING' AND outcome='PASSED'",Integer.class,owner)).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM direction_change_proposals WHERE account_id=? AND confirmed_assessment_id IS NOT NULL",Integer.class,owner)).isOne();
    }
}
