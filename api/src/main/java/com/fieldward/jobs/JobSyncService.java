package com.fieldward.jobs;

import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

@Service
public class JobSyncService {
    private static final int WRITE_BATCH_SIZE = 500;
    static final ThreadLocal<java.util.concurrent.atomic.AtomicBoolean> deadline = new ThreadLocal<>();
    private static void checkDeadline(long expiresAt) {
        var expired = deadline.get();
        if (System.nanoTime() >= expiresAt || Thread.currentThread().isInterrupted() || (expired != null && expired.get())) throw new IllegalStateException("Job sync interrupted or timed out");
    }
    private final JobMapper mapper;
    private final List<JobSource> sources;
    private final java.util.concurrent.ConcurrentMap<String, java.util.concurrent.ThreadPoolExecutor> fetchers = new java.util.concurrent.ConcurrentHashMap<>();
    private final org.springframework.transaction.support.TransactionTemplate transaction;
    private final java.time.Duration timeout;
    @org.springframework.beans.factory.annotation.Autowired
    JobSyncService(JobMapper mapper, List<JobSource> sources, org.springframework.transaction.PlatformTransactionManager manager) {
        this(mapper, sources, manager, java.time.Duration.ofSeconds(180));
    }
    JobSyncService(JobMapper mapper, List<JobSource> sources, org.springframework.transaction.PlatformTransactionManager manager, java.time.Duration timeout) {
        this.mapper = mapper; this.sources = sources; this.timeout = timeout;
        this.transaction = new org.springframework.transaction.support.TransactionTemplate(manager);
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public SyncResult sync(String sourceId) {
        JobSource source = sources.stream().filter(s -> s.id().equals(sourceId)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到岗位来源"));
        if (!source.authorized() || source.allowedHosts() == null || source.allowedHosts().isEmpty())
            throw new IllegalStateException("Job source is not authorized");
        long expiresAt = System.nanoTime() + timeout.toNanos();
        for (int attempt = 0; attempt < 5; attempt++) {
            var position = mapper.position(sourceId, false);
            JobSource.SourceBatch batch = fetchWithinDeadline(source, position.cursor(), expiresAt);
            checkDeadline(expiresAt);
            if (batch == null || batch.jobs() == null) throw new IllegalStateException("Invalid source response");
            SyncResult result = transaction.execute(status -> {
                checkDeadline(expiresAt);
                mapper.setTimeout(remainingMillis(expiresAt));
                var current = mapper.position(sourceId, true);
                mapper.setTimeout(remainingMillis(expiresAt));
                if (current.generation() != position.generation()) return null;
                var seen = new java.util.HashSet<String>();
                var pending = new java.util.LinkedHashMap<String,JobSource.SourceJob>();
                for (var job : batch.jobs()) {
                    checkDeadline(expiresAt);
                    if (job == null || job.sourceJobId() == null || job.sourceJobId().isBlank() || job.title() == null || job.title().isBlank() || job.requirements() == null || job.sourceUrl() == null) throw new IllegalStateException("Invalid source job");
                    if (!JobSourcePolicy.permits(source, job.sourceUrl())) throw new IllegalStateException("Job source URL is not allowed");
                    // A cursor-based source may send successive revisions for one key in the same feed.
                    if (pending.size() == WRITE_BATCH_SIZE || pending.containsKey(job.sourceJobId())) {
                        mapper.saveBatch(sourceId,List.copyOf(pending.values()));
                        pending.clear();
                    }
                    pending.put(job.sourceJobId(),job);
                    seen.add(job.sourceJobId());
                }
                mapper.saveBatch(sourceId,List.copyOf(pending.values()));
                String[] seenKeys = seen.toArray(String[]::new);
                if (source.tracksMissingForVerification()) mapper.markUnseen(sourceId,seenKeys);
                if (source.completeSnapshot() && batch.completeSnapshot()) mapper.closeMissing(sourceId,seenKeys);
                checkDeadline(expiresAt);
                mapper.advance(sourceId, batch.cursor());
                return new SyncResult(batch.jobs().size(), batch.cursor());
            });
            if (result != null) return result;
        }
        throw new IllegalStateException("Job source changed during repeated sync attempts");
    }
    private JobSource.SourceBatch fetchWithinDeadline(JobSource source, String cursor, long expiresAt) {
        long remaining = expiresAt - System.nanoTime();
        if (remaining <= 0) throw new IllegalStateException("Job sync timed out");
        var executor = fetchers.computeIfAbsent(source.id(), id -> new java.util.concurrent.ThreadPoolExecutor(1, 1, 0, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.ArrayBlockingQueue<>(1), Thread.ofPlatform().daemon().name("job-fetch-" + id + "-", 0).factory(), new java.util.concurrent.ThreadPoolExecutor.AbortPolicy()));
        var future = executor.submit(() -> source.fetchChanges(cursor));
        try {
            return future.get(remaining, java.util.concurrent.TimeUnit.NANOSECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new IllegalStateException("Job sync timed out", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Job sync interrupted", e);
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) throw failure;
            throw new IllegalStateException("Job source fetch failed", e.getCause());
        } finally {
            future.cancel(true);
            executor.remove((Runnable) future);
        }
    }
    private static long remainingMillis(long expiresAt) {
        long nanos = expiresAt - System.nanoTime();
        if (nanos <= 0) throw new IllegalStateException("Job sync timed out");
        return Math.max(1, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(nanos));
    }
    @jakarta.annotation.PreDestroy void close() { fetchers.values().forEach(java.util.concurrent.ExecutorService::shutdownNow); }
    @Transactional
    public void remove(long id) {
        if (mapper.remove(id) == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到岗位");
    }
    public record SyncResult(int received, String cursor) {}
}
