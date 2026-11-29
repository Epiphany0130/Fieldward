package com.fieldward.resume;

import com.fieldward.mentor.ForgetSourceBarrier;
import java.util.HashSet;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class ResumeOcrJobs {
    private final ResumeOcrMapper mapper;
    private final ForgetSourceBarrier barrier;
    private final TransactionTemplate tx;

    ResumeOcrJobs(ResumeOcrMapper mapper, ForgetSourceBarrier barrier, TransactionTemplate tx) {
        this.mapper = mapper; this.barrier = barrier; this.tx = tx;
    }

    ResumeOcrMapper.Job claim() {
        return tx.execute(status -> {
            int offset = 0;
            int expired = 0;
            var busy = new HashSet<Long>();
            while (true) {
                var candidates = mapper.candidates(offset);
                if (candidates.isEmpty()) return null;
                // Expiration changes the result set, so only advance past candidates that remain.
                for (var candidate : candidates) {
                    if (busy.contains(candidate.accountId())) { offset++; continue; }
                    if (!barrier.tryLock(candidate.accountId())) { busy.add(candidate.accountId()); offset++; continue; }
                    if (mapper.expire(candidate) != 0) {
                        if (++expired == 100) return null;
                        continue;
                    }
                    var job = mapper.claim(candidate);
                    if (job != null) return job;
                    offset++;
                }
            }
        });
    }

    ResumeOcrMapper.Input input(ResumeOcrMapper.Job job) { return mapper.input(job); }

    void settle(ResumeOcrMapper.Job job, String status, String text) {
        tx.executeWithoutResult(transaction -> {
            barrier.lock(job.accountId());
            mapper.settle(job, status, text);
        });
    }
}
