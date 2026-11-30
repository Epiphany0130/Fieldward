package com.fieldward.mentor;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

@Service
class CareerPlans {
    private static final Logger log = LoggerFactory.getLogger(CareerPlans.class);
    private final CareerMapper careers;
    private final org.springframework.jdbc.core.JdbcTemplate db;
    private final LegacyCareerBackfill legacy;
    private final MentorConversationMapper conversations;
    private final MentorResumeMapper resumes;
    private final CareerWrites writes;
    private final CareerFit fit;
    private final MentorModel model;
    private final JsonMapper json;
    private final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

    CareerPlans(CareerMapper careers, MentorConversationMapper conversations, MentorResumeMapper resumes,
                CareerWrites writes, CareerFit fit, MentorModel model, JsonMapper json, LegacyCareerBackfill legacy, org.springframework.jdbc.core.JdbcTemplate db) {
        this.db = db;
        this.careers = careers;
        this.legacy = legacy;
        this.conversations = conversations;
        this.resumes = resumes;
        this.writes = writes;
        this.fit = fit;
        this.model = model;
        this.json = json;
    }

    State state(long accountId) {
        var workspace = conversations.findWorkspace(accountId);
        var directions = db.query("SELECT id,title,description,roles FROM career_directions ORDER BY id", (rs, row) -> {
            String id = rs.getString("id");
            return new Option(id, rs.getString("title"), rs.getString("description"), rs.getString("roles"),
                    db.queryForList("SELECT title FROM career_route_items WHERE direction_id=? AND version=(SELECT max(version) FROM career_route_versions WHERE direction_id=?) ORDER BY position LIMIT 3", String.class, id, id));
        });
        if (workspace == null || workspace.latestResumeVersion() == null) {
            return new State(Long.toString(accountId), null, null, false, null, directions, CareerCatalog.SOURCE);
        }
        var document = resumes.catalog(Long.parseLong(workspace.conversationId()), null, 1).getFirst();
        return new State(Long.toString(accountId), workspace.latestResumeVersion(), workspace.resumeName(),
                writes.waitingForText(document.readable(), document.ocrStatus()), current(accountId),
                directions, CareerCatalog.SOURCE);
    }

    ExplorationState beginExploration(long accountId) {
        return writes.beginExploration(accountId);
    }

    Summary start(long accountId, long resumeVersion, String directionId) {
        var claim = writes.claim(accountId, directionId, resumeVersion);
        if (claim.start()) {
            try {
                workers.execute(() -> analyze(claim, claim.selection()));
            } catch (RejectedExecutionException exception) {
                writes.fail(claim.assessment());
            }
        }
        return summary(careers.current(accountId));
    }

    private void analyze(CareerWrites.Claim claim, CareerDirections.Selection direction) {
        var assessment = claim.assessment();
        try {
            if (!claim.input().text().isBlank() && !model.available()) throw new IOException("Mentor model unavailable");
            writes.finish(claim, fit.analyze(direction.direction(), claim.input(), direction.route(), new MentorModel.UsageContext(assessment.accountId(), "career_assessment", null, "career:" + assessment.id() + ":" + assessment.attempt())));
            legacy.tryImport(assessment.accountId(), assessment.id());
        } catch (InterruptedException exception) {
            writes.fail(assessment);
            Thread.currentThread().interrupt();
        } catch (IOException exception) {
            log.warn("Career assessment {} failed: {}", assessment.id(), exception.getMessage());
            writes.fail(assessment);
        } catch (RuntimeException exception) {
            log.warn("Career assessment {} failed ({})", assessment.id(), exception.getClass().getSimpleName());
            writes.fail(assessment);
        }
    }

    Summary current(long accountId) {
        var stored = careers.current(accountId);
        if (stored != null) legacy.tryImport(accountId, stored.id());
        return summary(stored);
    }

    Summary archived(long accountId, long id) {
        var stored = careers.find(accountId, id);
        if (stored != null) legacy.tryImport(accountId, id);
        return summary(stored);
    }

    boolean needsOnboarding(long conversation) {
        return careers.needsOnboarding(conversation);
    }

    String guidance(long conversation, java.util.Set<MentorProvenance.Reference> references) {
        var assessment = careers.currentForConversation(conversation);
        if (assessment != null) references.add(new MentorProvenance.Reference(MentorProvenance.Type.ASSESSMENT, assessment.id()));
        var active = summary(assessment);
        if (active == null || active.report() == null) return "";
        var report = active.report();
        return "以下结构化学习数据来自工作台。根据当前目标和用户回答，用一次一个问题或小练习的方式继续引导。"
                + "技能掌握程度以核验结果为准。尚未完成核验时，提示学生在学习路线确认标记并从核验旁聊开始。"
                + "简历证据仅代表学生自述，掌握程度需要后续核验。INTERVIEW_READY 表示可准备模拟面试，当前还没有开始任何面试。\n"
                + json.writeValueAsString(Map.of("目标方向", active.directionTitle(), "分析版本", active.resumeVersion(),
                        "阶段", report.stage(), "技术证据", report.skills(), "学习路线", report.roadmap()));
    }

    private Summary summary(CareerMapper.Assessment stored) {
        if (stored == null) return null;
        String title = db.query("SELECT title FROM career_directions WHERE id=?", (rs, row) -> rs.getString(1), stored.directionId()).stream().findFirst().orElseGet(() -> CareerCatalog.require(stored.directionId()).title());
        var report = stored.report() == null ? null : json.readValue(stored.report(), CareerFit.Report.class);
        if (report != null) report = report.withoutMatch();
        return new Summary(Long.toString(stored.id()), stored.resumeVersion(), stored.directionId(), title,
                stored.status(), report, report != null && !report.usesCurrentAnalysis());
    }

    @PreDestroy
    void destroy() {
        workers.shutdownNow();
    }

    record ExplorationState(String conversationId) {}
    record Option(String id, String title, String description, String roles, List<String> topics) {}
    record Summary(String id, long resumeVersion, String directionId, String directionTitle, CareerMapper.Status status,
                   CareerFit.Report report, boolean needsReanalysis) {}
    record State(String accountId, Long resumeVersion, String resumeName, boolean waitingForText, Summary current,
                 List<Option> directions, String referenceUrl) {}
}
