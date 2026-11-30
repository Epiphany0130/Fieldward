package com.fieldward.jobs;

import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ApplicationService {
    private static final Set<String> STATUSES = Set.of("INTERESTED", "APPLIED", "INTERVIEW", "OFFER", "REJECTED", "WITHDRAWN");
    private final ApplicationStore store;
    private final JobMapper jobs;
    private final List<JobSource> sources;
    ApplicationService(ApplicationStore store, JobMapper jobs, List<JobSource> sources) { this.store=store; this.jobs=jobs; this.sources=sources; }
    private void requireJob(long jobId) {
        if (jobs.listActive().stream().noneMatch(job -> job.id() == jobId && sources.stream().anyMatch(source -> source.id().equals(job.sourceId()) && JobSourcePolicy.permits(source, job.sourceUrl()))))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到可用岗位");
    }
    private boolean permitted(JobMapper.JobView job) {
        return sources.stream().anyMatch(source -> source.id().equals(job.sourceId()) && JobSourcePolicy.permits(source, job.sourceUrl()));
    }
    List<JobMapper.JobView> trackedClosedJobs(long accountId) {
        return jobs.listTrackedClosed(accountId).stream().filter(this::permitted).toList();
    }
    private List<JobMapper.JobView> availableForProgress(long accountId) {
        return java.util.stream.Stream.concat(jobs.listActive().stream().filter(this::permitted), trackedClosedJobs(accountId).stream()).toList();
    }
    @Transactional public void favorite(long accountId, long jobId, boolean enabled) { requireJob(jobId); store.favorite(accountId, jobId, enabled); }
    @Transactional public ApplicationStore.View updateProgress(long accountId, long jobId, String status, String requestId) {
        if (!STATUSES.contains(status) || requestId == null || requestId.isBlank() || requestId.length() > 200 || requestId.indexOf(0) >= 0)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效的进度或请求编号");
        if (trackedClosedJobs(accountId).stream().noneMatch(job -> job.id() == jobId)) requireJob(jobId);
        return store.updateProgress(accountId, jobId, status, requestId);
    }
    static String conditionHint(String userValue, String jobText, boolean stale) {
        if (stale || userValue == null || jobText == null || userValue.isBlank() || jobText.isBlank()) return "UNKNOWN";
        if (!userValue.matches("20\\d{2}") || !jobText.matches("20\\d{2}")) return "UNKNOWN";
        return userValue.equals(jobText) ? "MATCH" : "DIFFERENT";
    }
    static String graduationRequirement(String text) {
        var years = java.util.regex.Pattern.compile("(?<!\\d)20\\d{2}(?!\\d)").matcher(text);
        if (!years.find()) return "";
        String onlyYear = years.group();
        if (years.find() || text.matches("(?s).*(?:及以后|及以上|及之前|及以下|之后|之前|以上|以下|不限|不招|不接受|不考虑|不含|不包含|排除|除外|非应届|非毕业|往届|历届|应往届|优先|为主|可放宽|不局限|不限制|皆可|均可|其他届|其它届|其他年份|其它年份).*")) return "";
        var matcher = java.util.regex.Pattern.compile("(?:毕业|届别)[^\\n。；;]{0,20}?(20\\d{2})|(?<!\\d)(20\\d{2})\\s*届").matcher(text);
        if (!matcher.find()) return "";
        String year = matcher.group(1) == null ? matcher.group(2) : matcher.group(1);
        if (matcher.find()) return ""; // Ambiguous ranges or multiple cohorts require confirmation.
        return year.equals(onlyYear) ? year : "";
    }
    @Transactional public void saveHint(long accountId, long jobId, String field, HintInput input) {
        if (!Set.of("graduation", "location", "startTime", "duration").contains(field) || input == null || input.userValue() == null || input.userValue().length() > 200 || input.revision() < 0 || input.userValue().indexOf(0) >= 0)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效的条件提示");
        var item = jobs.listActiveVersioned().stream().filter(v -> v.job().id() == jobId && sources.stream().anyMatch(source -> source.id().equals(v.job().sourceId()) && JobSourcePolicy.permits(source, v.job().sourceUrl()))).findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,"找不到可用岗位"));
        if (item.version() != input.jobVersion()) throw new ResponseStatusException(HttpStatus.CONFLICT,"岗位内容已更新，请重新确认");
        String extracted = field.equals("graduation") ? graduationRequirement(item.job().requirements()) : "";
        store.saveHint(accountId,jobId,field,input.jobVersion(),extracted,input.userValue(),input.revision());
    }
    List<HintView> hints(long accountId) {
        var available = jobs.listActiveVersioned().stream().filter(v -> sources.stream().anyMatch(source -> source.id().equals(v.job().sourceId()) && JobSourcePolicy.permits(source,v.job().sourceUrl()))).collect(java.util.stream.Collectors.toMap(v -> v.job().id(), v -> v));
        return store.hints(accountId).stream().filter(h -> available.containsKey(h.jobId())).map(h -> new HintView(h.jobId(),h.field(),h.jobVersion(),h.jobText(),h.userValue(),h.revision(),conditionHint(h.userValue(),h.jobText(),h.jobVersion() != available.get(h.jobId()).version()))).toList();
    }
    record HintInput(long jobVersion, String userValue, long revision) {}
    record HintView(long jobId, String field, long jobVersion, String jobText, String userValue, long revision, String result) {}
    public boolean isApplicationMessage(String message) { return ApplicationMessage.isProgressStatement(message); }
    @Transactional public String updateFromMessage(long accountId, String message, String requestId) {
        if (!ApplicationMessage.isProgressStatement(message)) return null;
        var available = availableForProgress(accountId);
        var intent = ApplicationMessage.parse(message, available);
        if (intent == null) return "请明确要更新进度的岗位名称；如有同名岗位，请在岗位页面更新。";
        updateProgress(accountId, intent.jobId(), intent.status(), requestId);
        String title = available.stream().filter(job -> job.id() == intent.jobId()).findFirst().orElseThrow().title();
        return "已更新「" + title + "」的投递进度：" + switch (intent.status()) { case "APPLIED" -> "已投递"; case "INTERVIEW" -> "面试中"; case "OFFER" -> "已获录用"; case "REJECTED" -> "未通过"; default -> "已撤回"; } + "。";
    }
    public boolean mayDescribeProgress(String message) { return ApplicationMessage.mayDescribeProgress(message); }

    @Transactional public String updateFromInterpretation(long accountId, String message, String requestId, String title, String status) {
        var available = availableForProgress(accountId);
        var intent = ApplicationMessage.grounded(message, available, title, status);
        if (intent == null) return "请明确说明岗位名称和已经发生的投递进度；如有同名岗位，请在岗位页面更新。";
        updateProgress(accountId, intent.jobId(), intent.status(), requestId);
        return "已更新「" + title + "」的投递进度：" + switch (intent.status()) { case "APPLIED" -> "已投递"; case "INTERVIEW" -> "面试中"; case "OFFER" -> "已获录用"; case "REJECTED" -> "未通过"; default -> "已撤回"; } + "。";
    }
    List<ApplicationStore.View> list(long accountId) {
        var available = jobs.listActive().stream().filter(job -> sources.stream().anyMatch(source -> source.id().equals(job.sourceId()) && JobSourcePolicy.permits(source,job.sourceUrl()))).map(JobMapper.JobView::id).collect(java.util.stream.Collectors.toSet());
        trackedClosedJobs(accountId).forEach(job -> available.add(job.id()));
        return store.list(accountId).stream().filter(entry -> available.contains(entry.jobId())).toList();
    }
}
