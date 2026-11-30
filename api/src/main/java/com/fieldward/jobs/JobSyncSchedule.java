package com.fieldward.jobs;

import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class JobSyncSchedule {
    private static final Logger log = LoggerFactory.getLogger(JobSyncSchedule.class);
    private final JobSyncService service;
    private final List<JobSource> sources;
    private final JobSourceRegistry registry;
    private final java.util.concurrent.atomic.AtomicBoolean reconciling = new java.util.concurrent.atomic.AtomicBoolean();
    private final ExecutorService coordinator = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("job-sync-coordinator-", 0).factory());
    private final Set<String> active = ConcurrentHashMap.newKeySet();
    private final ExecutorService workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(16), Thread.ofPlatform().daemon().name("job-sync-", 0).factory(), new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("job-sync-deadline-", 0).factory());
    JobSyncSchedule(JobSyncService service, List<JobSource> sources, JobSourceRegistry registry) {
        this.service = service; this.sources = sources; this.registry = registry;
        deadlines.setRemoveOnCancelPolicy(true);
    }
    @Scheduled(fixedDelayString = "${fieldward.jobs.sync-interval-ms:3600000}", initialDelayString = "${fieldward.jobs.sync-initial-delay-ms:60000}")
    void syncAll() {
        if (!reconciling.compareAndSet(false, true)) return;
        try {
            coordinator.execute(() -> {
                try { registry.reconcile(); dispatch(); }
                catch (RuntimeException e) { log.warn("Job source reconciliation failed", e); }
                finally { reconciling.set(false); }
            });
        } catch (RejectedExecutionException e) { reconciling.set(false); }
    }
    private void dispatch() {
        for (var source : sources) {
            if (!source.authorized() || !active.add(source.id())) continue;
            String id = source.id();
            try { workers.execute(() -> runSource(id)); }
            catch (RejectedExecutionException e) { active.remove(id); log.warn("Job sync queue full: {}", id); }
        }
    }
    private void runSource(String id) {
        var thread = Thread.currentThread();
        var expired = new java.util.concurrent.atomic.AtomicBoolean();
        var guard = new Object();
        var finished = new boolean[]{false};
        JobSyncService.deadline.set(expired);
        var deadline = deadlines.schedule(() -> { synchronized (guard) {
            if (!finished[0]) { expired.set(true); thread.interrupt(); }
        } }, 180, TimeUnit.SECONDS);
        try { service.sync(id); }
        catch (RuntimeException e) { log.warn("Job source {} failed to sync", id, e); }
        finally {
            synchronized (guard) { finished[0] = true; deadline.cancel(false); }
            JobSyncService.deadline.remove();
            active.remove(id);
            Thread.interrupted();
        }
    }
    @jakarta.annotation.PreDestroy void close() { coordinator.shutdownNow(); workers.shutdownNow(); deadlines.shutdownNow(); }
}
