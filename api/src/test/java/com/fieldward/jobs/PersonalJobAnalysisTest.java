package com.fieldward.jobs;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;

class PersonalJobAnalysisTest {
    private final JsonMapper json = new JsonMapper();
    @Test void validatesGroundedCitationsAndPreservesUnverifiedRequirements() {
        var response = json.readTree("""
          {"percent":65,"findings":[{"requirement":"熟悉 SQL","status":"SUPPORTED","evidenceIds":[12],"resumeQuote":""},{"requirement":"项目经验","status":"PENDING","evidenceIds":[],"resumeQuote":""}]}
          """);
        var result = PersonalJobAnalysis.validate(response, "熟悉 SQL；项目经验", "", Set.of(12L));
        assertThat(result.percent()).isNull();
        assertThat(result.findings()).extracting(PersonalJobAnalysis.Finding::status).containsExactly("SUPPORTED", "PENDING");
    }
    @Test void rejectsInventedCitationsUnsupportedClaimsAndExcludedFields() {
        for (String finding : List.of(
                "{\"requirement\":\"不存在\",\"status\":\"PENDING\",\"evidenceIds\":[],\"resumeQuote\":\"\"}",
                "{\"requirement\":\"熟悉 SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":[99],\"resumeQuote\":\"\"}",
                "{\"requirement\":\"熟悉 SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":[],\"resumeQuote\":\"\"}",
                "{\"requirement\":\"工作地点上海\",\"status\":\"PENDING\",\"evidenceIds\":[],\"resumeQuote\":\"\"}")) {
            var response = json.readTree("{\"percent\":50,\"findings\":[" + finding + "]}");
            assertThatThrownBy(() -> PersonalJobAnalysis.validate(response, "熟悉 SQL；工作地点上海", "", Set.of(12L))).isInstanceOf(IllegalArgumentException.class);
        }
    }
    @Test void selfReportAloneCannotProduceScore() {
        var response=json.readTree("{\"percent\":100,\"findings\":[{\"requirement\":\"项目经验\",\"status\":\"SELF_REPORTED\",\"evidenceIds\":[],\"resumeQuote\":\"开发项目\"}]}");
        assertThat(PersonalJobAnalysis.validate(response,"项目经验","开发项目",Set.of()).percent()).isNull();
    }

    @Test void missingJobClauseCannotProduceCompleteCoverageScore() {
        var response=json.readTree("{\"percent\":100,\"findings\":[{\"requirement\":\"熟悉 SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":[12],\"resumeQuote\":\"\"}]}");
        assertThat(PersonalJobAnalysis.validate(response,"熟悉 SQL；项目经验","",Set.of(12L)).percent()).isNull();
    }

    @Test void storedFindingsNeverRetainResumeQuotes() {
        var result=new PersonalJobAnalysis.Result(null,List.of(new PersonalJobAnalysis.Finding("项目经验","SELF_REPORTED",List.of(),"隐私项目描述")));
        assertThat(PersonalJobAnalysis.forStorage(result).findings().getFirst().resumeQuote()).isEmpty();
    }

}
