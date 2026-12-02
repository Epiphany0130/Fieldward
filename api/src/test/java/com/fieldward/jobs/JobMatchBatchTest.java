package com.fieldward.jobs;

import com.fieldward.PostgresIntegrationTest;
import com.fieldward.account.AccountPrincipal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class JobMatchBatchTest extends PostgresIntegrationTest {
    @Autowired JobMatchStore store;
    @Autowired JobMapper mapper;
    @MockitoSpyBean JdbcTemplate db;

    @Test void listingManyJobsReadsOwnedEvidenceAndSnapshotsOnceWithoutCharging() {
        String key = "batch-"+UUID.randomUUID();
        long owner = student(), other = student();
        long ready = job(key,"SQL"), invalid = job(key,"Java"), pending = job(key,"Redis");
        var controller = controller(key);
        var hidden = controller.list(principal(other));
        assertThat(hidden).hasSize(3).allSatisfy(entry -> {
            assertThat(entry.match().status()).isEqualTo("DIAGNOSIS_REQUIRED");
            assertThat(entry.match().result().percent()).isNull();
            assertThat(entry.match().evidenceDigest()).isNull();
        });
        assertThat(db.queryForObject("SELECT count(*) FROM job_requirement_snapshots WHERE job_version_id IN (?,?,?)",Integer.class,ready,invalid,pending)).isZero();
        diagnose(owner);
        evidence(owner,"mine"); evidence(other,"private");
        var requirement = new JobMatchService.Requirement("sql","SQL","SQL");
        store.saveRequirements(ready,List.of(requirement));
        store.saveRequirements(invalid,List.of(requirement));
        clearInvocations(db);
        var list=controller.list(principal(owner));
        assertThat(sqlCalls("FROM capability_evidence WHERE account_id")).as("owned evidence reads per list").isOne();
        assertThat(sqlCalls("FROM job_requirement_snapshots s JOIN")).as("snapshot reads per list").isOne();
        assertThat(sqlCalls("FROM career_capabilities")).as("capability catalog reads per list").isOne();
        assertThat(sqlCalls("INSERT INTO job_requirement_snapshots")).as("queue insert statements per list").isOne();
        assertThat(sqlCalls("UPDATE job_requirement_snapshots SET status='FAILED'")).as("lease cleanup statements per list").isOne();
        assertThat(list).extracting(e->e.match().status()).containsExactly("PENDING","UNVERIFIED","ESTIMATE");
        assertThat(list).extracting(e->e.match().evidenceDigest()).doesNotContainNull().containsOnly(list.getFirst().match().evidenceDigest());
        assertThat(list.getLast().match().result().matched()).singleElement().satisfies(m->assertThat(m.sourceId()).isEqualTo("mine"));
        assertThat(list).allSatisfy(e->assertThat(e.match().result().percent()).isNull());
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=?",Integer.class,owner)).isZero();
        clearInvocations(db);
        assertThat(controller("no-such-source").list(principal(owner))).isEmpty();
        assertThat(sqlCalls("FROM capability_evidence WHERE account_id")).isZero();
        assertThat(sqlCalls("INSERT INTO job_requirement_snapshots")).isZero();
    }

    @Test void concurrentBatchRequestsCreateOneSnapshotPerJobWithoutCharging() throws Exception {
        String key = "batch-"+UUID.randomUUID();
        long account = student();
        diagnose(account);
        var versions = List.of(job(key, "SQL"), job(key, "Java"), job(key, "Redis"));
        var start = new CyclicBarrier(2);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var first = threads.submit(() -> { start.await(5, TimeUnit.SECONDS); return store.matches(account, versions); });
            var second = threads.submit(() -> { start.await(5, TimeUnit.SECONDS); return store.matches(account, versions.reversed()); });
            var result = first.get(10, TimeUnit.SECONDS);
            assertThat(result).isEqualTo(second.get(10, TimeUnit.SECONDS));
            assertThat(result).hasSize(3);
            assertThat(result.values()).extracting(JobMatchStore.View::status).containsOnly("PENDING");
        }
        assertThat(db.queryForObject("SELECT count(*) FROM job_requirement_snapshots WHERE job_version_id=ANY(?::bigint[])",
                Integer.class, (Object) versions.toArray(Long[]::new))).isEqualTo(versions.size());
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=?",Integer.class,account)).isZero();
    }

    @Test void evidenceCommittedDuringAListAppearsOnlyInTheNextBatch() throws Exception {
        String key = "batch-"+UUID.randomUUID();
        long owner = student();
        diagnose(owner);
        var versions = List.of(job(key,"SQL"), job(key,"SQL"));
        var requirement = new JobMatchService.Requirement("sql","SQL","SQL");
        versions.forEach(version -> store.saveRequirements(version,List.of(requirement)));
        evidence(owner,"before");
        var snapshotsRead = new CountDownLatch(1);
        var evidenceCommitted = new CountDownLatch(1);
        doAnswer(invocation -> {
            Object rows = invocation.callRealMethod();
            snapshotsRead.countDown();
            assertThat(evidenceCommitted.await(5,TimeUnit.SECONDS)).isTrue();
            return rows;
        }).when(db).query(contains("FROM job_requirement_snapshots s JOIN"),
                org.mockito.ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<Object>>any(), any(Object[].class));
        try (var thread = Executors.newSingleThreadExecutor()) {
            var request = thread.submit(() -> store.matches(owner, versions));
            try {
                assertThat(snapshotsRead.await(5,TimeUnit.SECONDS)).isTrue();
                evidence(owner,"after");
            } finally {
                evidenceCommitted.countDown();
            }
            var before = request.get(5,TimeUnit.SECONDS);
            var after = store.matches(owner, versions);
            assertThat(before.values()).hasSize(2).allSatisfy(view ->
                    assertThat(view.result().matched().getFirst().sourceId()).isEqualTo("before"));
            assertThat(after.values()).hasSize(2).allSatisfy(view -> {
                assertThat(view.result().matched().getFirst().sourceId()).isEqualTo("after");
                assertThat(view.evidenceDigest()).isNotEqualTo(before.get(view.jobVersion()).evidenceDigest());
            });
        }
    }

    private long sqlCalls(String fragment) {
        return mockingDetails(db).getInvocations().stream().filter(call ->
                call.getArguments().length>0 && call.getArguments()[0] instanceof String sql && sql.contains(fragment)
                        && (call.getMethod().getName().equals("update") || call.getMethod().getName().equals("query")))
                .filter(call -> call.getMethod().getParameterCount()==1 || call.getMethod().getParameterTypes()[1]==Object[].class
                        || call.getMethod().getParameterTypes()[1]==org.springframework.jdbc.core.RowMapper.class
                        || call.getMethod().getParameterTypes()[1]==org.springframework.jdbc.core.RowCallbackHandler.class).count();
    }
    private JobMatchController controller(String key) {
        var source=mock(JobSource.class);
        when(source.id()).thenReturn(key);
        when(source.authorized()).thenReturn(true);
        when(source.allowedHosts()).thenReturn(java.util.Set.of("example.com"));
        return new JobMatchController(mapper,store,mock(PersonalJobAnalysisService.class),List.of(source));
    }
    private AccountPrincipal principal(long id) {
        var p=mock(AccountPrincipal.class); when(p.accountId()).thenReturn(id); return p;
    }
    private long job(String key,String text) {
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES (?,'fixture',true) ON CONFLICT DO NOTHING",key);
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES (?,?) RETURNING id",Long.class,key,UUID.randomUUID().toString());
        return db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'title',?,'https://example.com/test') RETURNING id",Long.class,job,text);
    }
    private long student() {
        return db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'test','x','STUDENT') RETURNING id",Long.class,UUID.randomUUID()+"@test.invalid");
    }
    private void diagnose(long owner) {
        var session=UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,?,'DIAGNOSIS','PHONE','COMPLETED')",session,owner,session.toString());
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'r','{}','{}')",session,owner);
    }
    private void evidence(long owner,String source) {
        db.update("INSERT INTO capability_evidence(account_id,capability_id,source_type,source_id,outcome) VALUES (?,'sql','LEARNING',?,'PASSED')",owner,source);
    }
}
