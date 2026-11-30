package com.fieldward.jobs;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ApplicationServiceTest {
    private final ApplicationStore store = mock(ApplicationStore.class);
    private final JobMapper jobs = mock(JobMapper.class);
    private final JobSource source = new JobSource() {
        public String id() { return "ok"; }
        public boolean authorized() { return true; }
        public Set<String> allowedHosts() { return Set.of("example.com"); }
        public SourceBatch fetchChanges(String cursor) { throw new UnsupportedOperationException(); }
    };
    private final ApplicationService service = new ApplicationService(store, jobs, List.of(source));
    private JobMapper.JobView job(String url) { return new JobMapper.JobView(1,"ok","a","ACTIVE","岗位","要求",url,null); }

    @Test void favoritesOnlyAuthorizedJobsForCurrentAccount() {
        when(jobs.listActive()).thenReturn(List.of(job("https://example.com/job")));
        service.favorite(7, 1, true);
        verify(store).favorite(7, 1, true);
        when(jobs.listActive()).thenReturn(List.of(job("https://evil.test/job")));
        assertThatThrownBy(() -> service.favorite(7, 1, true)).isInstanceOf(RuntimeException.class);
        verifyNoMoreInteractions(store);
    }

    @Test void chatUpdatesOnlyUnambiguousAuthorizedJob() {
        when(jobs.listActive()).thenReturn(List.of(job("https://example.com/job")));
        assertThat(service.updateFromMessage(7, "我已投递岗位", "mentor-turn:1")).contains("更新");
        verify(store).updateProgress(7, 1, "APPLIED", "mentor-turn:1");
        assertThat(service.updateFromMessage(7, "我已投递", "mentor-turn:2")).contains("明确");
        assertThat(service.updateFromMessage(7, "我可能投递岗位", "mentor-turn:3")).isNull();
        when(jobs.listActive()).thenReturn(List.of(job("https://example.com/job"),job("https://example.com/other")));
        assertThat(service.updateFromMessage(7, "我已投递岗位", "mentor-turn:4")).contains("明确");
        verifyNoMoreInteractions(store);
    }

    @Test void manualProgressDoesNotRequireCreditsAndPassesIdempotencyKey() {
        when(jobs.listActive()).thenReturn(List.of(job("https://example.com/job")));
        service.updateProgress(7, 1, "INTERVIEW", "request-1");
        verify(store).updateProgress(7, 1, "INTERVIEW", "request-1");
        assertThatThrownBy(() -> service.updateProgress(7, 1, "INVALID", "request-2")).isInstanceOf(RuntimeException.class);
        verifyNoMoreInteractions(store);
    }
    @Test void sourceClosedTrackedApplicationRemainsVisibleAndCanBeUpdated() {
        var closed = new JobMapper.JobView(1,"ok","a","SOURCE_CLOSED","岗位","要求","https://example.com/job",null);
        var tracked = new ApplicationStore.View(1, true, "APPLIED", null);
        when(jobs.listTrackedClosed(7)).thenReturn(List.of(closed));
        when(store.list(7)).thenReturn(List.of(tracked));
        when(store.updateProgress(7, 1, "INTERVIEW", "closed-update")).thenReturn(tracked);
        assertThat(service.list(7)).containsExactly(tracked);
        assertThat(service.trackedClosedJobs(7)).containsExactly(closed);
        service.updateProgress(7, 1, "INTERVIEW", "closed-update");
        verify(store).updateProgress(7, 1, "INTERVIEW", "closed-update");
        assertThat(service.updateFromMessage(7, "我已投递岗位", "mentor-turn:closed")).contains("已投递");
        verify(store).updateProgress(7, 1, "APPLIED", "mentor-turn:closed");
        assertThat(service.list(8)).isEmpty();
        assertThatThrownBy(() -> service.updateProgress(8, 1, "INTERVIEW", "other")).isInstanceOf(RuntimeException.class);
    }
    @Test void conditionHintsCompareSelectedValuesAndDoNotPreventApplication() {
        assertThat(ApplicationService.graduationRequirement("招聘2026届毕业生")).isEqualTo("2026");
        assertThat(ApplicationService.graduationRequirement("2026-2027届毕业生")).isEmpty();
        assertThat(ApplicationService.graduationRequirement("毕业时间不限")).isEmpty();
        assertThat(ApplicationService.graduationRequirement("2026届及往届")).isEmpty();
        assertThat(ApplicationService.graduationRequirement("2026届或往届")).isEmpty();
        assertThat(ApplicationService.graduationRequirement("2026届优先")).isEmpty();
        assertThat(ApplicationService.graduationRequirement("不招2026届")).isEmpty();
        assertThat(ApplicationService.graduationRequirement("2026届除外")).isEmpty();
        assertThat(ApplicationService.graduationRequirement("2026届，其他届别也可")).isEmpty();
        assertThat(ApplicationService.conditionHint("2026", "2027", false)).isEqualTo("DIFFERENT");
        assertThat(ApplicationService.conditionHint("2026", "2026", false)).isEqualTo("MATCH");
        assertThat(ApplicationService.conditionHint("2026", "2026", true)).isEqualTo("UNKNOWN");
        assertThat(ApplicationService.conditionHint("", "2026", false)).isEqualTo("UNKNOWN");
        when(jobs.listActive()).thenReturn(List.of(job("https://example.com/job")));
        service.updateProgress(7, 1, "APPLIED", "request-hints");
        verify(store).updateProgress(7, 1, "APPLIED", "request-hints");
    }
    @Test void modelSuggestionsMustBeGroundedAndUseTheCurrentAccountAndTurnKey() {
        when(jobs.listActive()).thenReturn(List.of(job("https://example.com/job")));
        assertThat(service.updateFromInterpretation(7, "我昨天投了岗位", "mentor-turn:5", "岗位", "APPLIED")).contains("已更新");
        verify(store).updateProgress(7, 1, "APPLIED", "mentor-turn:5");
        assertThat(service.updateFromInterpretation(8, "我想投岗位", "mentor-turn:6", "岗位", "APPLIED")).contains("明确");
        assertThat(service.updateFromInterpretation(8, "我昨天投了岗位", "mentor-turn:7", "岗位", "OFFER")).contains("明确");
        verifyNoMoreInteractions(store);
    }
}
