package com.fieldward.jobs;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class JobMatchServiceTest {
    private final JobMatchService service = new JobMatchService();
    private final List<JobMatchService.Requirement> requirements = List.of(
            new JobMatchService.Requirement("sql", "SQL", "熟悉 SQL"),
            new JobMatchService.Requirement("java", "Java", "使用 Java 开发"));

    @Test void diagnosisIsRequiredAndMissingRequirementsDoNotProduceFictitiousScores() {
        assertThat(service.calculate(false, requirements, List.of()).percent()).isNull();
        assertThat(service.calculate(true, List.of(), List.of()).percent()).isNull();
    }

    @Test void onlyVerifiedEvidenceCountsAndResultsRetainSourceTrace() {
        var evidence = List.of(new JobMatchService.Evidence(1, "sql", "LEARNING", "lesson-1", "PASSED"),
                new JobMatchService.Evidence(2, "java", "SELF_REPORT", "resume-1", "PENDING"));
        var result = service.calculate(true, requirements, evidence);
        assertThat(result.percent()).isEqualTo(50);
        assertThat(result.matched()).extracting(JobMatchService.Matched::evidenceId).containsExactly(1L);
        assertThat(result.pending()).extracting(JobMatchService.Requirement::capabilityId).containsExactly("java");
        assertThat(result.matched().getFirst().sourceId()).isEqualTo("lesson-1");
        assertThat(result.matched().getFirst().requirement().sourceText()).isEqualTo("熟悉 SQL");
    }

    @Test void latestEvidenceControlsStatusAndDuplicatesDoNotIncreaseScore() {
        var evidence = List.of(new JobMatchService.Evidence(1, "sql", "LEARNING", "1", "PASSED"),
                new JobMatchService.Evidence(2, "sql", "INTERVIEW", "2", "NEEDS_PRACTICE"));
        var result = service.calculate(true, requirements, evidence);
        assertThat(result.percent()).isNull();
        assertThat(result.missing()).extracting(JobMatchService.Requirement::capabilityId).containsExactly("sql");
        assertThat(result.pending()).extracting(JobMatchService.Requirement::capabilityId).containsExactly("java");
    }
    @Test void newerSelfReportDoesNotOverrideVerifiedEvidenceBeforeReassessment() {
        var evidence = List.of(new JobMatchService.Evidence(1, "sql", "LEARNING", "lesson", "PASSED"),
                new JobMatchService.Evidence(2, "sql", "SELF_REPORT", "resume", "PENDING"),
                new JobMatchService.Evidence(3, "sql", "LEGACY_VERIFICATION", "legacy", "NEEDS_PRACTICE"));
        var result = service.calculate(true, requirements, evidence);
        assertThat(result.matched()).extracting(JobMatchService.Matched::evidenceId).containsExactly(1L);
        assertThat(result.pending()).extracting(JobMatchService.Requirement::capabilityId).containsExactly("java");
    }
    @Test void absentOrUntrustedEvidenceIsUnknownAndCannotInventAZeroScore() {
        var unknown = service.calculate(true, requirements, List.of());
        assertThat(unknown.percent()).isNull();
        assertThat(unknown.pending()).containsExactlyElementsOf(requirements);
        assertThat(unknown.missing()).isEmpty();
        var untrusted = service.calculate(true, requirements, List.of(
                new JobMatchService.Evidence(1, "sql", "SELF_REPORT", "resume", "NEEDS_PRACTICE")));
        assertThat(untrusted.percent()).isNull();
        assertThat(untrusted.pending()).containsExactlyElementsOf(requirements);
        assertThat(untrusted.missing()).isEmpty();
    }
    @Test void extractionRejectsUngroundedAndUnknownCapabilities() {
        var extractor = new JobRequirementExtractor(null, null);
        var input = List.of(new JobMatchService.Requirement("sql", "SQL", "熟悉 SQL"),
                new JobMatchService.Requirement("made-up", "Java", "掌握 Java"));
        assertThat(extractor.validate("熟悉 SQL；掌握 Java", input, java.util.Set.of("sql")))
                .extracting(JobMatchService.Requirement::capabilityId).containsExactly("sql", null);
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> extractor.validate("熟悉 SQL", input, java.util.Set.of("sql"))))
                .isInstanceOf(IllegalArgumentException.class);
    }
    @Test void unmappedRequirementsStayPending() {
        var result = service.calculate(true, List.of(new JobMatchService.Requirement(null, "项目经验", "有项目经验")), List.of());
        assertThat(result.percent()).isNull();
        assertThat(result.pending()).hasSize(1);
        assertThat(result.missing()).isEmpty();
    }
    @Test void extractsWithExistingModelAndValidatesSource() throws Exception {
        var model = org.mockito.Mockito.mock(com.fieldward.mentor.MentorModel.class);
        var json = new tools.jackson.databind.json.JsonMapper();
        org.mockito.Mockito.when(model.completeJson(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(json.readTree("{\"requirements\":[{\"capabilityId\":\"sql\",\"title\":\"SQL\",\"sourceText\":\"熟悉 SQL\"}]}"));
        var extractor = new JobRequirementExtractor(model, json);
        assertThat(extractor.extract("熟悉 SQL", java.util.Map.of("sql", "SQL"))).hasSize(1);
    }
    @Test void extractionExcludesNonScoringCriteriaAndRejectsDuplicateQuotes() {
        var extractor = new JobRequirementExtractor(null, null);
        var input = List.of(new JobMatchService.Requirement("sql", "SQL", "熟悉 SQL"),
                new JobMatchService.Requirement(null, "地点", "工作地点上海"),
                new JobMatchService.Requirement(null, "毕业", "2027 届毕业"),
                new JobMatchService.Requirement(null, "到岗", "下月到岗"),
                new JobMatchService.Requirement(null, "实习时长", "实习时长三个月"));
        assertThat(extractor.validate("熟悉 SQL；工作地点上海；2027 届毕业；下月到岗；实习时长三个月", input, java.util.Set.of("sql")))
                .extracting(JobMatchService.Requirement::title).containsExactly("SQL");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> extractor.validate("熟悉 SQL", List.of(input.getFirst(), input.getFirst()), java.util.Set.of("sql")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void legacyPassedEvidenceIsNotVerified() {
        var result=service.calculate(true,requirements,List.of(new JobMatchService.Evidence(1,"sql","LEGACY_VERIFICATION","old","PASSED")));
        assertThat(result.matched()).isEmpty();
        assertThat(result.pending()).extracting(JobMatchService.Requirement::capabilityId).contains("sql");
    }

}
