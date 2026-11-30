package com.fieldward.jobs;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.*;

class JobSyncScheduleTest {
    @Test void oneFailureDoesNotPreventOtherSourcesFromSyncing() {
        var service = mock(JobSyncService.class);
        JobSource first = mock(JobSource.class), second = mock(JobSource.class);
        when(first.authorized()).thenReturn(true); when(second.authorized()).thenReturn(true);
        when(first.id()).thenReturn("first"); when(second.id()).thenReturn("second");
        when(service.sync("first")).thenThrow(new IllegalStateException("unavailable"));
        var schedule = new JobSyncSchedule(service, List.of(first, second), mock(JobSourceRegistry.class));
        try {
            schedule.syncAll();
            verify(service, timeout(2000)).sync("first"); verify(service, timeout(2000)).sync("second");
        } finally { schedule.close(); }
    }
    @Test void slowSourceDoesNotBlockSchedulerOrOtherSource() throws Exception {
        var service = mock(JobSyncService.class);
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var secondDone = new java.util.concurrent.CountDownLatch(1);
        JobSource first = mock(JobSource.class), second = mock(JobSource.class);
        when(first.authorized()).thenReturn(true); when(second.authorized()).thenReturn(true);
        when(first.id()).thenReturn("slow"); when(second.id()).thenReturn("fast");
        when(service.sync("slow")).thenAnswer(inv -> { started.countDown(); release.await(); return null; });
        when(service.sync("fast")).thenAnswer(inv -> { secondDone.countDown(); return null; });
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        var schedule = new JobSyncSchedule(service, List.of(first, second), mock(JobSourceRegistry.class));
        try {
            var invocation = pool.submit(schedule::syncAll);
            org.assertj.core.api.Assertions.assertThat(started.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            org.assertj.core.api.Assertions.assertThat(secondDone.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            invocation.get(2, java.util.concurrent.TimeUnit.SECONDS);
        } finally { release.countDown(); schedule.close(); pool.shutdownNow(); }
    }
    @Test void reconcilesAuthorizationOffSchedulerThreadBeforeDispatch() throws Exception {
        var service = mock(JobSyncService.class);
        var registry = mock(JobSourceRegistry.class);
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        JobSource source = mock(JobSource.class);
        when(source.authorized()).thenReturn(true); when(source.id()).thenReturn("one");
        doAnswer(inv -> { started.countDown(); release.await(); return null; }).when(registry).reconcile();
        var schedule = new JobSyncSchedule(service, List.of(source), registry);
        try {
            schedule.syncAll();
            org.assertj.core.api.Assertions.assertThat(started.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            verify(service, never()).sync("one");
            release.countDown();
            verify(service, timeout(2000)).sync("one");
        } finally { release.countDown(); schedule.close(); }
    }
}
