package com.fieldward.mentor;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/** Run explicitly with -Dtest=BeginnerBrowserJourneyIT. */
class BeginnerBrowserJourneyIT extends BrowserJourneyFixture {
    @Test void newStudentLearnsChoosesDirectionCompletesDiagnosisAndSeesEvidenceBasedScores() throws Exception {
        job("合成数据实习","SQL");
        job("合成后端实习","SQL；Python");
        long owner = run("beginner", null, null);
        assertThat(db.queryForObject("SELECT content->'education'->>'school' FROM resume_versions WHERE account_id=? AND version=1", String.class, owner)).isEqualTo("合成大学");
        assertThat(db.queryForObject("SELECT count(*) FROM diagnosis_reports WHERE account_id=?", Integer.class, owner)).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=? AND source_type='DIAGNOSIS' AND outcome='PASSED'", Integer.class, owner)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=? AND source_type='LEARNING' AND capability_id='sql' AND outcome='PASSED'", Integer.class, owner)).isOne();
    }

}
