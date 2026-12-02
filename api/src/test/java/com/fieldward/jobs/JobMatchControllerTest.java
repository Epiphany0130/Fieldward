package com.fieldward.jobs;

import com.fieldward.account.AccountPrincipal;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class JobMatchControllerTest {
    @Test void ordersByCachedPersonalAiScoreAndLeavesUnscoredLast() {
        var mapper=mock(JobMapper.class); var store=mock(JobMatchStore.class); var personal=mock(PersonalJobAnalysisService.class); var principal=mock(AccountPrincipal.class);
        when(principal.accountId()).thenReturn(17L);
        var low=new JobMapper.JobView(1,"ok","a","ACTIVE","A","SQL","https://example.com/a",null);
        var high=new JobMapper.JobView(2,"ok","b","ACTIVE","B","SQL","https://example.com/b",null);
        var pending=new JobMapper.JobView(3,"ok","c","ACTIVE","C","SQL","https://example.com/c",null);
        when(mapper.listActiveVersioned()).thenReturn(List.of(new JobMapper.VersionedJob(low,1),new JobMapper.VersionedJob(pending,3),new JobMapper.VersionedJob(high,2)));
        var versions = List.of(1L,3L,2L);
        var views = new java.util.HashMap<Long, JobMatchStore.View>();
        for (long id : versions) views.put(id, new JobMatchStore.View("PENDING",id,0,null,new JobMatchService.Match(null,List.of(),List.of(),List.of())));
        when(store.matches(17,versions)).thenReturn(views);
        when(personal.cached(eq(17L),anyList())).thenReturn(java.util.Map.of(1L,new PersonalJobAnalysis.Result(0,List.of()),2L,new PersonalJobAnalysis.Result(80,List.of()),3L,new PersonalJobAnalysis.Result(null,List.of())));
        JobSource source=new JobSource() {
            public String id(){return "ok";} public boolean authorized(){return true;}
            public java.util.Set<String> allowedHosts(){return java.util.Set.of("example.com");}
            public SourceBatch fetchChanges(String cursor){throw new UnsupportedOperationException();}
        };
        var result=new JobMatchController(mapper,store,personal,List.of(source)).list(principal);
        assertThat(result).extracting(entry -> entry.job().id()).containsExactly(2L,1L,3L);
        assertThat(result.getFirst().personalAnalysis().percent()).isEqualTo(80);
        assertThat(result.get(1).personalAnalysis().percent()).isZero();
        assertThat(result.getLast().personalAnalysis().percent()).isNull();
    }
    @Test void filtersUnsafeSourcesAndUsesAuthenticatedAccount() {
        var mapper=mock(JobMapper.class); var store=mock(JobMatchStore.class); var personal=mock(PersonalJobAnalysisService.class); var principal=mock(AccountPrincipal.class);
        when(principal.accountId()).thenReturn(17L);
        var good=new JobMapper.JobView(1,"ok","a","ACTIVE","A","SQL","https://example.com/a",null);
        var bad=new JobMapper.JobView(2,"ok","b","ACTIVE","B","SQL","https://evil.test/b",null);
        when(mapper.listActiveVersioned()).thenReturn(List.of(new JobMapper.VersionedJob(good,3L),new JobMapper.VersionedJob(bad,4L)));
        when(store.matches(17,List.of(3L))).thenReturn(java.util.Map.of(3L,new JobMatchStore.View("PENDING",3,0,null,new JobMatchService.Match(null,List.of(),List.of(),List.of()))));
        JobSource source=new JobSource() {
            public String id(){return "ok";} public boolean authorized(){return true;}
            public java.util.Set<String> allowedHosts(){return java.util.Set.of("example.com");}
            public SourceBatch fetchChanges(String cursor){throw new UnsupportedOperationException();}
        };
        var controller=new JobMatchController(mapper,store,personal,List.of(source));
        assertThat(controller.list(principal)).hasSize(1);
        verify(store).matches(17,List.of(3L)); verifyNoMoreInteractions(store);
    }
}
