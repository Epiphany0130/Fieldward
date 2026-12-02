package com.fieldward.jobs;

import com.fieldward.account.AccountPrincipal;
import java.util.Comparator;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/jobs/matches")
class JobMatchController {
    private final JobMapper mapper;
    private final JobMatchStore store;
    private final List<JobSource> sources;
    private final PersonalJobAnalysisService personal;
    JobMatchController(JobMapper mapper, JobMatchStore store, PersonalJobAnalysisService personal, List<JobSource> sources) { this.mapper=mapper; this.store=store; this.personal=personal; this.sources=sources; }
    @GetMapping List<Entry> list(@AuthenticationPrincipal AccountPrincipal principal) {
        var items=mapper.listActiveVersioned().stream()
                .filter(item -> sources.stream().anyMatch(source -> source.id().equals(item.job().sourceId()) && JobSourcePolicy.permits(source,item.job().sourceUrl())))
                .toList();
        if (items.isEmpty()) return List.of();
        long account = principal.accountId();
        var versions = items.stream().map(JobMapper.VersionedJob::version).toList();
        var matches = store.matches(account, versions);
        var analyses = matches.values().stream().anyMatch(view -> !view.status().equals("DIAGNOSIS_REQUIRED"))
                ? personal.cached(account, versions) : java.util.Map.<Long, PersonalJobAnalysis.Result>of();
        return items.stream()
                .map(item -> new Entry(item.job(),matches.get(item.version()),analyses.get(item.version())))
                .sorted(Comparator.comparing((Entry entry) -> entry.personalAnalysis() == null ? null : entry.personalAnalysis().percent(),Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }
    record Entry(JobMapper.JobView job, JobMatchStore.View match, PersonalJobAnalysis.Result personalAnalysis) {}
}
