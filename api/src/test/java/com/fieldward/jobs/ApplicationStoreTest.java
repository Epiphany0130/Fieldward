package com.fieldward.jobs;

import com.fieldward.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import static org.assertj.core.api.Assertions.*;

class ApplicationStoreTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired ApplicationStore store;
    @Autowired JobMapper jobs;
    @Test @Transactional void closedTrackedJobsRespectOwnershipSourceAndRemoval() {
        long a = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES ('closed-a@test','a','x','STUDENT') RETURNING id",Long.class);
        long b = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES ('closed-b@test','b','x','STUDENT') RETURNING id",Long.class);
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('closed-test','test',true)");
        long job = db.queryForObject("INSERT INTO jobs(source_id,source_job_id,status) VALUES ('closed-test','a','SOURCE_CLOSED') RETURNING id",Long.class);
        db.update("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?, '岗位', '要求', 'https://example.com')", job);
        store.updateProgress(a,job,"APPLIED","one");
        assertThat(jobs.listTrackedClosed(a)).singleElement().satisfies(v -> assertThat(v.id()).isEqualTo(job));
        assertThat(jobs.listTrackedClosed(b)).isEmpty();
        db.update("UPDATE job_sources SET authorized=false WHERE id='closed-test'");
        assertThat(jobs.listTrackedClosed(a)).isEmpty();
        db.update("UPDATE job_sources SET authorized=true WHERE id='closed-test'");
        db.update("UPDATE jobs SET status='REMOVED' WHERE id=?",job);
        assertThat(jobs.listTrackedClosed(a)).isEmpty();
    }
    @Test @Transactional void retriesDoNotOverwriteNewerProgressAndAccountsAreIsolated() {
        long a = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES ('application-a@test','a','x','STUDENT') RETURNING id",Long.class);
        long b = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES ('application-b@test','b','x','STUDENT') RETURNING id",Long.class);
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('application-test','test',true)");
        long job = db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('application-test','a') RETURNING id",Long.class);
        store.favorite(a,job,true);
        store.updateProgress(a,job,"APPLIED","one");
        store.updateProgress(a,job,"INTERVIEW","two");
        store.updateProgress(a,job,"APPLIED","one");
        assertThat(store.list(a)).singleElement().satisfies(v -> { assertThat(v.status()).isEqualTo("INTERVIEW"); assertThat(v.favorite()).isTrue(); });
        assertThat(store.list(b)).isEmpty();
        store.updateProgress(b,job,"APPLIED","one");
        assertThat(store.list(b)).singleElement().satisfies(v -> assertThat(v.status()).isEqualTo("APPLIED"));
        assertThatThrownBy(() -> store.updateProgress(a,job,"REJECTED","one")).isInstanceOf(RuntimeException.class);
    }
    @Test @Transactional void conditionHintsAreIsolatedByAccountAndJob() {
        long a = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES ('hints-a@test','a','x','STUDENT') RETURNING id",Long.class);
        long b = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES ('hints-b@test','b','x','STUDENT') RETURNING id",Long.class);
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('hints-test','test',true)");
        long first = db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('hints-test','a') RETURNING id",Long.class);
        long second = db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('hints-test','b') RETURNING id",Long.class);
        long version = db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?, '岗位', '2026届', 'https://example.com') RETURNING id",Long.class,first);
        long version2 = db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?, '岗位', '要求', 'https://example.com') RETURNING id",Long.class,second);
        store.saveHint(a,first,"graduation",version,"2026","2027",0);
        assertThat(store.hints(a)).singleElement().satisfies(h -> assertThat(h.userValue()).isEqualTo("2027"));
        assertThat(store.hints(b)).isEmpty();
        store.saveHint(b,second,"location",version2,"","上海",0);
        store.saveHint(a,first,"location",version,"","北京",0);
        assertThat(store.hints(a)).hasSize(2);
        assertThatThrownBy(() -> store.saveHint(a,first,"graduation",version,"2026","2028",0)).isInstanceOf(RuntimeException.class);
        store.saveHint(a,first,"graduation",version,"2026","2028",1);
        assertThatThrownBy(() -> store.saveHint(a,first,"graduation",version,"2026","2029",1)).isInstanceOf(RuntimeException.class);
    }
}
