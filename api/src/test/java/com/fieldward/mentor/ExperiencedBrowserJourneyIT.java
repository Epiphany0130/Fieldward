package com.fieldward.mentor;

import java.nio.file.Files;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/** Run explicitly with -Dtest=ExperiencedBrowserJourneyIT. */
class ExperiencedBrowserJourneyIT extends BrowserJourneyFixture {
    @Test void uploadedProjectCanBeDiagnosedInterviewedReviewedAndUpdatedWithIndependentEvidence() throws Exception {
        var upload = temp.resolve("project.docx");
        try (var doc = new XWPFDocument(); var output = Files.newOutputStream(upload)) {
            doc.createParagraph().createRun().setText("Campus library project: built a Java catalog for a student club.");
            doc.write(output);
        }
        var sourceUrl = job("合成数据分析实习","SQL");
        long owner = run("experienced", upload, sourceUrl);
        assertThat(db.queryForObject("SELECT file_bytes FROM resume_uploads WHERE account_id=?",byte[].class,owner))
                .containsExactly(Files.readAllBytes(upload));
        var latest = db.queryForMap("SELECT version,content::text FROM resume_versions WHERE account_id=? ORDER BY version DESC LIMIT 1",owner);
        assertThat(((Number)latest.get("version")).intValue()).isEqualTo(3);
        var content = json.readTree((String)latest.get("content"));
        assertThat(content.path("experiences").size()).isOne();
        assertThat(content.path("experiences").toString()).contains("Campus library project").doesNotContain("COUNT(*)");
        assertThat(content.path("skills").toString()).contains("SQL");
        assertThat(db.queryForObject("SELECT count(*) FROM diagnosis_reports WHERE account_id=?",Integer.class,owner)).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM interview_reports r JOIN interview_session_context c USING(session_id) WHERE r.account_id=? AND c.resume_version=2 AND r.report->>'target'='合成数据分析实习'",Integer.class,owner)).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=? AND outcome='PASSED' AND source_type='LEARNING' AND capability_id='sql'",Integer.class,owner)).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM capability_evidence WHERE account_id=? AND outcome='PASSED' AND source_type='INTERVIEW'",Integer.class,owner)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM job_applications WHERE account_id=? AND favorite AND status IS NULL",Integer.class,owner)).isOne();
    }
}
