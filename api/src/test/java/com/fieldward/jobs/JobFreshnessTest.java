package com.fieldward.jobs;

import com.fieldward.PostgresIntegrationTest;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.*;

@Import(JobFreshnessTest.Config.class)
class JobFreshnessTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired JobSyncService sync;
    @Autowired JobMapper mapper;
    @Autowired Fake source;
    @TestConfiguration static class Config { @Bean Fake freshnessSource() { return new Fake(); } }
    static class Fake implements JobSource {
        volatile boolean missing, fail, invalid;
        public String id() { return "freshness-test"; }
        public boolean authorized() { return true; }
        public boolean tracksMissingForVerification() { return true; }
        public Set<String> allowedHosts() { return Set.of("example.com"); }
        public SourceBatch fetchChanges(String cursor) {
            if (fail) throw new IllegalStateException("network failure");
            if (invalid) return new SourceBatch(null, List.of(new SourceJob("bad", "Intern", "Work", "https://evil.example/bad")), false);
            return new SourceBatch(null, missing ? List.of() : List.of(new SourceJob("one", "Intern", "Work", "https://example.com/one")), false);
        }
    }
    @Test void missingAndOldListingsNeedVerificationWithoutBeingClosed() {
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('freshness-test','test',true) ON CONFLICT(id) DO UPDATE SET authorized=true");
        try {
            source.missing = false; sync.sync(source.id());
            assertThat(view().needsVerification()).isFalse();
            source.invalid = true;
            assertThatThrownBy(() -> sync.sync(source.id())).isInstanceOf(IllegalStateException.class);
            assertThat(view().needsVerification()).isFalse();
            source.invalid = false;
            source.missing = true; sync.sync(source.id());
            assertThat(view().needsVerification()).isTrue();
            assertThat(view().status()).isEqualTo("ACTIVE");
            source.missing = false; sync.sync(source.id());
            assertThat(view().needsVerification()).isFalse();
            db.update("UPDATE job_versions SET verified_at=now()-interval '3 hours' WHERE job_id=(SELECT id FROM jobs WHERE source_id='freshness-test')");
            source.fail = true;
            assertThatThrownBy(() -> sync.sync(source.id())).isInstanceOf(IllegalStateException.class);
            assertThat(view().needsVerification()).isTrue();
            assertThat(view().status()).isEqualTo("ACTIVE");
        } finally {
            source.fail = false; source.missing = false; source.invalid = false;
            db.update("DELETE FROM job_versions WHERE job_id IN (SELECT id FROM jobs WHERE source_id='freshness-test')");
            db.update("DELETE FROM jobs WHERE source_id='freshness-test'");
            db.update("DELETE FROM job_sources WHERE id='freshness-test'");
        }
    }
    private JobMapper.JobView view() { return mapper.listActive().stream().filter(j -> j.sourceId().equals(source.id())).findFirst().orElseThrow(); }
}
