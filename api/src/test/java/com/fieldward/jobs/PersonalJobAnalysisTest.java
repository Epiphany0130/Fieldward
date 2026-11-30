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
        var result = PersonalJobAnalysis.validate(response, "熟悉 SQL；项目经验", "", java.util.Map.of(12L,"sql"), java.util.Map.of("sql","SQL"));
        assertThat(result.percent()).isEqualTo(50);
        assertThat(result.findings()).extracting(PersonalJobAnalysis.Finding::status).containsExactly("SUPPORTED", "PENDING");
    }
    @Test void rejectsInventedCitationsUnsupportedClaimsAndExcludedFields() {
        for (String finding : List.of(
                "{\"requirement\":\"不存在\",\"status\":\"PENDING\",\"evidenceIds\":[],\"resumeQuote\":\"\"}",
                "{\"requirement\":\"熟悉 SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":[99],\"resumeQuote\":\"\"}",
                "{\"requirement\":\"熟悉 SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":[],\"resumeQuote\":\"\"}",
                "{\"requirement\":\"工作地点上海\",\"status\":\"PENDING\",\"evidenceIds\":[],\"resumeQuote\":\"\"}")) {
            var response = json.readTree("{\"percent\":50,\"findings\":[" + finding + "]}");
            assertThatThrownBy(() -> PersonalJobAnalysis.validate(response, "熟悉 SQL；工作地点上海", "", java.util.Map.of(12L,"sql"), java.util.Map.of("sql","SQL"))).isInstanceOf(IllegalArgumentException.class);
        }
    }
    @Test void locationAndCompensationAreNotScoringRequirements() {
        var response=json.readTree("{\"percent\":100,\"findings\":[{\"requirement\":\"熟悉 SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":[12],\"resumeQuote\":\"\"}]}");
        var result=PersonalJobAnalysis.validate(response,"熟悉 SQL；需在上海办公；薪资 200 元/天","",java.util.Map.of(12L,"sql"),java.util.Map.of("sql","SQL"));
        assertThat(result.percent()).isEqualTo(100);
        assertThat(result.findings()).extracting(PersonalJobAnalysis.Finding::requirement).containsExactly("熟悉 SQL");
    }
    @Test void negatedRequirementCannotBecomeSupported() {
        var response=json.readTree("{\"percent\":100,\"findings\":[{\"requirement\":\"无需掌握SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":[12],\"resumeQuote\":\"\"}]}");
        assertThatThrownBy(() -> PersonalJobAnalysis.validate(response,"无需掌握SQL","",java.util.Map.of(12L,"sql"),java.util.Map.of("sql","SQL"))).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void partialCitationCannotHideNegatedContext() {
        var response=json.readTree("{\"percent\":100,\"findings\":[{\"requirement\":\"掌握SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":[12],\"resumeQuote\":\"\"}]}");
        assertThatThrownBy(() -> PersonalJobAnalysis.validate(response,"无需掌握SQL","",java.util.Map.of(12L,"sql"),java.util.Map.of("sql","SQL"))).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void broadWordInCompoundCapabilityDoesNotProveRelatedness() {
        var response=json.readTree("{\"percent\":100,\"findings\":[{\"requirement\":\"软件测试\",\"status\":\"SUPPORTED\",\"evidenceIds\":[12],\"resumeQuote\":\"\"}]}");
        var result=PersonalJobAnalysis.validate(response,"软件测试","",java.util.Map.of(12L,"git-delivery"),java.util.Map.of("git-delivery","Git、测试、交付"));
        assertThat(result.percent()).isNull();
        assertThat(result.findings().getFirst().status()).isEqualTo("PENDING");
    }
    @Test void oldCachedFindingsAreRevalidatedBeforeReuse() {
        var old=new PersonalJobAnalysis.Result(100,List.of(new PersonalJobAnalysis.Finding("无需掌握SQL","SUPPORTED",List.of(12L),"")));
        var result=PersonalJobAnalysis.revalidate(old,"无需掌握SQL","",java.util.Map.of(12L,"sql"),java.util.Map.of("sql","SQL"),java.util.Map.of(),json);
        assertThat(result.percent()).isNull();
        assertThat(result.findings()).isEmpty();
    }
    @Test void otherNonRequirementsDoNotAffectScore() {
        var response=json.readTree("{\"percent\":100,\"findings\":[{\"requirement\":\"熟悉 SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":[12],\"resumeQuote\":\"\"}]}");
        var result=PersonalJobAnalysis.validate(response,"熟悉 SQL；2026届；远程办公；Java 非必需","",java.util.Map.of(12L,"sql"),java.util.Map.of("sql","SQL"));
        assertThat(result.percent()).isEqualTo(100);
    }
    @Test void structuredClassificationMustCoverEveryClauseAndRejectUnknown() {
        var complete=json.readTree("{\"clauses\":[{\"text\":\"熟悉 SQL\",\"kind\":\"TECHNICAL\"},{\"text\":\"远程办公\",\"kind\":\"CONDITION\"}]}");
        assertThat(PersonalJobAnalysis.scoringText(complete,"熟悉 SQL；远程办公")).isEqualTo("熟悉 SQL");
        var omitted=json.readTree("{\"clauses\":[{\"text\":\"熟悉 SQL\",\"kind\":\"TECHNICAL\"}]}");
        assertThat(PersonalJobAnalysis.scoringText(omitted,"熟悉 SQL；远程办公")).isNull();
        var unknown=json.readTree("{\"clauses\":[{\"text\":\"熟悉 SQL\",\"kind\":\"UNKNOWN\"}]}");
        assertThat(PersonalJobAnalysis.scoringText(unknown,"熟悉 SQL")).isNull();
    }
    @Test void ordinaryDescriptionsCanBeOtherButMixedConditionCannotHideSkills() {
        var description=json.readTree("{\"clauses\":[{\"text\":\"职位职责\",\"kind\":\"OTHER\"},{\"text\":\"熟悉 Python\",\"kind\":\"TECHNICAL\"},{\"text\":\"团队介绍\",\"kind\":\"OTHER\"}]}");
        assertThat(PersonalJobAnalysis.scoringText(description,"职位职责；熟悉 Python；团队介绍")).isEqualTo("熟悉 Python");
        var mixed=json.readTree("{\"clauses\":[{\"text\":\"熟悉Python\",\"kind\":\"TECHNICAL\"},{\"text\":\"工作地点上海且熟悉SQL\",\"kind\":\"CONDITION\"}]}");
        assertThat(PersonalJobAnalysis.scoringText(mixed,"熟悉Python；工作地点上海且熟悉SQL")).isNull();
    }
    @Test void negationDoesNotHideSeparatePositiveRequirement() {
        var response=json.readTree("{\"clauses\":[{\"text\":\"熟悉SQL\",\"kind\":\"TECHNICAL\"},{\"text\":\"无需经验但要求 Python\",\"kind\":\"CONDITION\"}]}");
        assertThat(PersonalJobAnalysis.scoringText(response,"熟悉SQL；无需经验但要求 Python",java.util.Map.of("sql","SQL","python","Python"))).isNull();
    }
    @Test void classificationCannotHideRecognizedCapabilityAsOther() {
        var response=json.readTree("{\"clauses\":[{\"text\":\"SQL\",\"kind\":\"OTHER\"}]}");
        assertThat(PersonalJobAnalysis.scoringText(response,"SQL",java.util.Map.of("sql","SQL"))).isNull();
    }
    @Test void cachedResultUsesOnlyVerifiedScoringClauses() {
        var old=new PersonalJobAnalysis.Result(100,List.of(new PersonalJobAnalysis.Finding("SQL","SUPPORTED",List.of(12L),"")),"SQL",null);
        var result=PersonalJobAnalysis.revalidate(old,"职位职责；SQL；团队介绍","",java.util.Map.of(12L,"sql"),java.util.Map.of("sql","SQL"),java.util.Map.of(),json);
        assertThat(result.percent()).isEqualTo(100);
    }
    @Test void unscoredCachedResultCannotBecomeScoreOnRead() {
        var old=new PersonalJobAnalysis.Result(null,List.of(new PersonalJobAnalysis.Finding("SQL","SUPPORTED",List.of(12L),"")));
        assertThat(PersonalJobAnalysis.revalidate(old,"SQL","",java.util.Map.of(12L,"sql"),java.util.Map.of("sql","SQL"),java.util.Map.of(),json).percent()).isNull();
    }
    @Test void selfReportAloneCannotProduceScore() {
        var response=json.readTree("{\"percent\":100,\"findings\":[{\"requirement\":\"项目经验\",\"status\":\"SELF_REPORTED\",\"evidenceIds\":[],\"resumeQuote\":\"开发项目\"}]}");
        assertThat(PersonalJobAnalysis.validate(response,"项目经验","开发项目",java.util.Map.of(), java.util.Map.of()).percent()).isNull();
    }

    @Test void missingJobClauseCannotProduceCompleteCoverageScore() {
        var response=json.readTree("{\"percent\":100,\"findings\":[{\"requirement\":\"熟悉 SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":[12],\"resumeQuote\":\"\"}]}");
        var result=PersonalJobAnalysis.validate(response,"熟悉 SQL；项目经验；工作地点上海","",java.util.Map.of(12L,"sql"), java.util.Map.of("sql","SQL"));
        assertThat(result.percent()).isEqualTo(50);
        assertThat(result.findings()).extracting(PersonalJobAnalysis.Finding::requirement).containsExactly("熟悉 SQL", "项目经验");
        assertThat(result.findings().get(1).status()).isEqualTo("PENDING");
    }

    @Test void storedFindingsNeverRetainResumeQuotes() {
        var result=new PersonalJobAnalysis.Result(null,List.of(new PersonalJobAnalysis.Finding("项目经验","SELF_REPORTED",List.of(),"隐私项目描述")));
        assertThat(PersonalJobAnalysis.forStorage(result).findings().getFirst().resumeQuote()).isEmpty();
    }

    @Test void mixedLocationAndTechnicalRequirementsKeepTheTechnicalClause() {
        var response=json.readTree("{\"percent\":100,\"findings\":[{\"requirement\":\"熟悉 SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":[12],\"resumeQuote\":\"\"}]}");
        var result=PersonalJobAnalysis.validate(response,"熟悉 SQL，工作地点上海；项目经验","",java.util.Map.of(12L,"sql"), java.util.Map.of("sql","SQL"));
        assertThat(result.percent()).isEqualTo(50);
        assertThat(result.findings()).extracting(PersonalJobAnalysis.Finding::requirement).containsExactly("熟悉 SQL", "项目经验");
    }

    @Test void joinedAttendanceConditionDoesNotHideTechnicalRequirement() {
        var response=json.readTree("{\"percent\":100,\"findings\":[{\"requirement\":\"熟悉 SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":[12],\"resumeQuote\":\"\"}]}");
        assertThat(PersonalJobAnalysis.validate(response,"熟悉 SQL 并可每周到岗3天；项目经验","",java.util.Map.of(12L,"sql"), java.util.Map.of("sql","SQL")).percent()).isEqualTo(50);
    }
    @Test void noSupportedEvidenceProducesNoBillableScore() {
        var response=json.readTree("{\"percent\":0,\"findings\":[{\"requirement\":\"SQL\",\"status\":\"PENDING\",\"evidenceIds\":[],\"resumeQuote\":\"\"}]}");
        assertThat(PersonalJobAnalysis.validate(response,"SQL","",java.util.Map.of(), java.util.Map.of()).percent()).isNull();
    }

    @Test void unrelatedOwnedEvidenceCannotSupportRequirement() {
        var response=json.readTree("{\"percent\":100,\"findings\":[{\"requirement\":\"熟悉 SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":[12],\"resumeQuote\":\"\"}]}");
        var result=PersonalJobAnalysis.validate(response,"熟悉 SQL","",java.util.Map.of(12L,"java-backend:java"),java.util.Map.of("java-backend:java","Java 与集合"));
        assertThat(result.percent()).isNull();
        assertThat(result.findings().getFirst().status()).isEqualTo("PENDING");
        assertThat(result.findings().getFirst().evidenceIds()).isEmpty();
    }

    @Test void compoundTechnicalRequirementsCannotBeCoveredByJustOneEvidence() {
        var response=json.readTree("{\"percent\":100,\"findings\":[{\"requirement\":\"熟悉 Java\",\"status\":\"SUPPORTED\",\"evidenceIds\":[12],\"resumeQuote\":\"\"}]}");
        var result=PersonalJobAnalysis.validate(response,"熟悉 Java 和 Python","",java.util.Map.of(12L,"java-backend:java"),java.util.Map.of("java-backend:java","Java 与集合"));
        assertThat(result.percent()).isEqualTo(50);
        assertThat(result.findings()).extracting(PersonalJobAnalysis.Finding::requirement).containsExactly("熟悉 Java", "Python");
        assertThat(result.findings().get(1).status()).isEqualTo("PENDING");
    }
    @Test void unsupportedCitationsAreRemovedEvenWhenAnotherCitationIsRelated() {
        var response=json.readTree("{\"percent\":100,\"findings\":[{\"requirement\":\"熟悉 SQL\",\"status\":\"SUPPORTED\",\"evidenceIds\":[12,13],\"resumeQuote\":\"\"}]}");
        var result=PersonalJobAnalysis.validate(response,"熟悉 SQL","",java.util.Map.of(12L,"sql",13L,"java-backend:java"),java.util.Map.of("sql","SQL","java-backend:java","Java 与集合"));
        assertThat(result.findings().getFirst().evidenceIds()).containsExactly(12L);
    }

    @Test void conjunctionCharactersInsideOrdinaryWordsDoNotSplitRequirements() {
        var response=json.readTree("{\"percent\":0,\"findings\":[{\"requirement\":\"负责团队协调与沟通\",\"status\":\"PENDING\",\"evidenceIds\":[],\"resumeQuote\":\"\"}]}");
        var result=PersonalJobAnalysis.validate(response,"负责团队协调与沟通","",java.util.Map.of(),java.util.Map.of());
        assertThat(result.findings()).extracting(PersonalJobAnalysis.Finding::requirement).containsExactly("负责团队协调与沟通");
    }

    @Test void projectExperienceRemainsPendingAlongsideSupportedSkill() {
        var response=json.readTree("{\"percent\":100,\"findings\":[{\"requirement\":\"熟悉 Java\",\"status\":\"SUPPORTED\",\"evidenceIds\":[12],\"resumeQuote\":\"\"}]}");
        var result=PersonalJobAnalysis.validate(response,"熟悉 Java 并具备项目经验","",java.util.Map.of(12L,"java-backend:java"),java.util.Map.of("java-backend:java","Java 与集合"));
        assertThat(result.percent()).isEqualTo(50);
        assertThat(result.findings()).extracting(PersonalJobAnalysis.Finding::requirement).containsExactly("熟悉 Java", "项目经验");
        assertThat(result.findings().get(1).status()).isEqualTo("PENDING");
    }
    @Test void chineseProjectRequirementIsNotHiddenByAnotherRequirement() {
        var response=json.readTree("{\"percent\":0,\"findings\":[{\"requirement\":\"数据处理\",\"status\":\"PENDING\",\"evidenceIds\":[],\"resumeQuote\":\"\"}]}");
        var result=PersonalJobAnalysis.validate(response,"数据处理和项目管理","",java.util.Map.of(),java.util.Map.of());
        assertThat(result.findings()).extracting(PersonalJobAnalysis.Finding::requirement).containsExactly("数据处理", "项目管理");
    }

    @Test void failedAssessedCapabilityCanProduceZeroButUnknownCannot() {
        var response=json.readTree("{\"percent\":0,\"findings\":[{\"requirement\":\"SQL\",\"status\":\"PENDING\",\"evidenceIds\":[],\"resumeQuote\":\"\"}]}");
        var result=PersonalJobAnalysis.validate(response,"SQL","",java.util.Map.of(),java.util.Map.of("sql","SQL"),java.util.Map.of(42L,"sql"));
        assertThat(result.percent()).isZero();
        assertThat(result.findings().getFirst().evidenceIds()).containsExactly(42L);
        assertThat(PersonalJobAnalysis.validate(response,"SQL；项目经验","",java.util.Map.of(),java.util.Map.of("sql","SQL"),java.util.Map.of(42L,"sql")).percent()).isNull();
    }
    @Test void conjunctionWithProjectExperienceCannotBeCoveredBySkillAlone() {
        var response=json.readTree("{\"percent\":100,\"findings\":[{\"requirement\":\"熟悉Java并有项目经验\",\"status\":\"SUPPORTED\",\"evidenceIds\":[12],\"resumeQuote\":\"\"}]}");
        var result=PersonalJobAnalysis.validate(response,"熟悉Java并有项目经验","",java.util.Map.of(12L,"java"),java.util.Map.of("java","Java"));
        assertThat(result.percent()).isNull();
        assertThat(result.findings().getFirst().status()).isEqualTo("PENDING");
    }

    @Test void joinedTechnicalRequirementsCannotBeFullySupportedByOneSkill() {
        var response=json.readTree("{\"percent\":100,\"findings\":[{\"requirement\":\"熟悉Java并掌握Python\",\"status\":\"SUPPORTED\",\"evidenceIds\":[12],\"resumeQuote\":\"\"}]}");
        var result=PersonalJobAnalysis.validate(response,"熟悉Java并掌握Python","",java.util.Map.of(12L,"java"),java.util.Map.of("java","Java"));
        assertThat(result.percent()).isNull();
        assertThat(result.findings().getFirst().status()).isEqualTo("PENDING");
        assertThat(result.findings()).extracting(PersonalJobAnalysis.Finding::requirement).contains("熟悉Java", "掌握Python");
    }
    @Test void joinedTechnicalRequirementsCannotProduceZeroFromOneFailedSkill() {
        var response=json.readTree("{\"percent\":0,\"findings\":[{\"requirement\":\"熟悉Java并掌握Python\",\"status\":\"PENDING\",\"evidenceIds\":[],\"resumeQuote\":\"\"}]}");
        var result=PersonalJobAnalysis.validate(response,"熟悉Java并掌握Python","",java.util.Map.of(),java.util.Map.of("java","Java"),java.util.Map.of(12L,"java"));
        assertThat(result.percent()).isNull();
        assertThat(result.findings()).extracting(PersonalJobAnalysis.Finding::requirement).contains("熟悉Java", "掌握Python");
    }

    @Test void chineseParallelRequirementsCannotBeCoveredByOneEvidence() {
        var supported=json.readTree("{\"percent\":100,\"findings\":[{\"requirement\":\"熟悉数据库和计算机网络\",\"status\":\"SUPPORTED\",\"evidenceIds\":[12],\"resumeQuote\":\"\"}]}");
        var failed=json.readTree("{\"percent\":0,\"findings\":[{\"requirement\":\"熟悉数据库和计算机网络\",\"status\":\"PENDING\",\"evidenceIds\":[],\"resumeQuote\":\"\"}]}");
        var catalog=java.util.Map.of("database","数据库");
        var positive=PersonalJobAnalysis.validate(supported,"熟悉数据库和计算机网络","",java.util.Map.of(12L,"database"),catalog);
        assertThat(positive.percent()).isNull();
        assertThat(positive.findings().getFirst().status()).isEqualTo("PENDING");
        assertThat(PersonalJobAnalysis.validate(failed,"熟悉数据库和计算机网络","",java.util.Map.of(),catalog,java.util.Map.of(12L,"database")).percent()).isNull();
    }

    @Test void storedResumeQuoteCanBeReconstructedFromSameSnapshotWithoutPersistingText() {
        var result=new PersonalJobAnalysis.Result(null,List.of(new PersonalJobAnalysis.Finding("项目经验","SELF_REPORTED",List.of(),"隐私项目描述")));
        String resume="某段隐私项目描述及其背景";
        var stored=PersonalJobAnalysis.forStorage(result,resume);
        assertThat(json.writeValueAsString(stored)).doesNotContain("隐私项目描述");
        assertThat(PersonalJobAnalysis.hydrate(stored,resume).findings().getFirst().resumeQuote()).isEqualTo("隐私项目描述");
        assertThat(PersonalJobAnalysis.hydrate(stored,"短").findings().getFirst().resumeQuote()).isEmpty();
    }

}
