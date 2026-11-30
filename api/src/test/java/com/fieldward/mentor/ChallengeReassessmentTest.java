package com.fieldward.mentor;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
class ChallengeReassessmentTest {
    private final JsonMapper json = new JsonMapper();
    @Test void onlyAcceptsBoundEvidenceAndKnownRelations() {
        assertThat(ChallengeReassessment.validate(json.readTree("{\"relation\":\"CONFLICTS\",\"evidenceId\":42}"),42)).isEqualTo("CONFLICTS");
        assertThat(ChallengeReassessment.validate(json.readTree("{\"relation\":\"UNCERTAIN\",\"evidenceId\":42}"),42)).isEqualTo("UNCERTAIN");
        assertThatThrownBy(() -> ChallengeReassessment.validate(json.readTree("{\"relation\":\"CONFLICTS\",\"evidenceId\":43}"),42)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ChallengeReassessment.validate(json.readTree("{\"relation\":\"PROVED\",\"evidenceId\":42}"),42)).isInstanceOf(IllegalArgumentException.class);
        assertThat(ChallengeReassessment.validate(json.readTree("{\"relation\":\"ALIGNS\",\"evidenceId\":42}"),42)).isEqualTo("ALIGNS");
    }
}
