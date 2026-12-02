package com.fieldward.jobs;

import com.sun.net.httpserver.HttpServer;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Replays Lever HTTP pages through its production parser, sync transaction and matching worker. */
class LeverSnapshotSyncTest {
    record PagePair(String first, String second) {}
    record Job(String key, long id, String rowTransaction, long version, OffsetDateTime verified, boolean needsVerification) {}

    @Test void unchangedPagesOnlyRefreshVerificationAndFailedPaginationIsAtomic() throws Exception {
        var json = new JsonMapper();
        String stable = posting("stable","SQL");
        String original = posting("edited","Java");
        String revised = posting("edited","Python");
        // A full first Lever page forces a second HTTP request. Senior roles are filtered by the adapter.
        String full = "[" + stable + ",{\"text\":\"Senior Engineer\"}".repeat(99) + "]";
        var response = new AtomicReference<>(new PagePair(full,"[" + original + "]"));
        var requests = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/v0/postings/getwingapp", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            requests.add(query);
            String page = query.equals("mode=json&skip=0&limit=100") ? response.get().first() : response.get().second();
            try (exchange) {
                if (page == null) exchange.sendResponseHeaders(503,-1);
                else {
                    byte[] body = page.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200,body.length);
                    exchange.getResponseBody().write(body);
                }
            }
        });
        server.start();
        try (var postgres = EmbeddedPostgres.start()) {
            var data = postgres.getPostgresDatabase();
            Flyway.configure().dataSource(data).baselineVersion("1").load().baseline();
            Flyway.configure().dataSource(data).load().migrate();
            var db = new JdbcTemplate(data);
            var jobs = new JobMapper(db);
            var source = new LeverJobSource(json, uri -> {
                assertThat(uri.getHost()).isEqualTo("api.lever.co");
                return LeverJobSource.get(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + uri.getRawPath() + "?" + uri.getRawQuery()));
            });
            jobs.register(source.id(),true);
            var sync = new JobSyncService(jobs,List.of(source),new DataSourceTransactionManager(data));
            try {
                var store = new JobMatchStore(db,json,new JobMatchService());
                long student = diagnosedStudent(db);
                var extractor = mock(JobRequirementExtractor.class);
                when(extractor.available()).thenReturn(true);
                when(extractor.extract(anyString(),anyMap())).thenAnswer(call -> {
                    String requirement = call.<String>getArgument(0).strip();
                    return List.of(new JobMatchService.Requirement(null,requirement,requirement));
                });
                var worker = new JobMatchWorker(store,extractor,List.of(source),true);

                assertThat(sync.sync(source.id()).received()).isEqualTo(2);
                var first = current(db);
                assertThat(first).containsOnlyKeys("stable","edited");
                processCurrentJobs(student,jobs,store,worker);
                verify(extractor,times(2)).extract(anyString(),anyMap());

                assertThat(sync.sync(source.id()).received()).isEqualTo(2);
                var repeated = current(db);
                for (String key : first.keySet()) {
                    assertThat(repeated.get(key).id()).isEqualTo(first.get(key).id());
                    assertThat(repeated.get(key).version()).isEqualTo(first.get(key).version());
                    assertThat(repeated.get(key).verified()).isAfter(first.get(key).verified());
                    assertThat(repeated.get(key).rowTransaction()).as("unchanged job %s should not be rewritten",key)
                            .isEqualTo(first.get(key).rowTransaction());
                }
                processCurrentJobs(student,jobs,store,worker);
                verify(extractor,times(2)).extract(anyString(),anyMap());

                response.set(new PagePair(full,"[" + revised + "]"));
                sync.sync(source.id());
                var edited = current(db);
                assertThat(edited.get("stable").version()).isEqualTo(first.get("stable").version());
                assertThat(edited.get("edited").id()).isEqualTo(first.get("edited").id());
                assertThat(edited.get("edited").version()).isGreaterThan(first.get("edited").version());
                processCurrentJobs(student,jobs,store,worker);
                verify(extractor,times(3)).extract(anyString(),anyMap());
                verify(extractor).extract(contains("Python"),anyMap());

                var beforeFailure = jobs.position(source.id(),false);
                response.set(new PagePair(full.replace("SQL","uncommitted text"),null));
                assertThatThrownBy(() -> sync.sync(source.id())).isInstanceOf(IllegalStateException.class);
                assertThat(current(db)).isEqualTo(edited);
                assertThat(jobs.position(source.id(),false)).isEqualTo(beforeFailure);
                assertThat(requests).containsExactly("mode=json&skip=0&limit=100","mode=json&skip=100&limit=100",
                        "mode=json&skip=0&limit=100","mode=json&skip=100&limit=100",
                        "mode=json&skip=0&limit=100","mode=json&skip=100&limit=100",
                        "mode=json&skip=0&limit=100","mode=json&skip=100&limit=100");

                // A successful short feed can omit a still-open listing.
                response.set(new PagePair("[" + stable + "]","[]"));
                sync.sync(source.id());
                var missing = current(db);
                assertThat(missing.get("edited").needsVerification()).isTrue();
                assertThat(missing.get("edited").verified()).isEqualTo(edited.get("edited").verified());
                assertThat(missing.get("stable").needsVerification()).isFalse();
                sync.sync(source.id());
                assertThat(current(db).get("edited").rowTransaction()).isEqualTo(missing.get("edited").rowTransaction());
                assertThat(db.queryForObject("SELECT count(*) FROM job_versions",Integer.class)).isEqualTo(3);
                processCurrentJobs(student,jobs,store,worker);
                verify(extractor,times(3)).extract(anyString(),anyMap());
            } finally { sync.close(); }
        } finally { server.stop(0); }
    }

    private static long diagnosedStudent(JdbcTemplate db) {
        long student = db.queryForObject("""
                INSERT INTO accounts(email,display_name,password_hash,role)
                VALUES ('student@example.invalid','Synthetic','unused','STUDENT') RETURNING id
                """,Long.class);
        var session = java.util.UUID.randomUUID();
        db.update("INSERT INTO realtime_sessions(id,account_id,start_request,purpose,mode,status) VALUES (?,?,'fixture','DIAGNOSIS','PHONE','COMPLETED')",session,student);
        db.update("INSERT INTO diagnosis_reports(session_id,account_id,request_id,input,report) VALUES (?,?,'fixture','{}','{}')",session,student);
        return student;
    }

    private static void processCurrentJobs(long student, JobMapper jobs, JobMatchStore store, JobMatchWorker worker) {
        var active = jobs.listActiveVersioned();
        active.forEach(job -> store.match(student,job.version()));
        active.forEach(job -> worker.process());
    }

    private static Map<String,Job> current(JdbcTemplate db) {
        return db.query("""
                SELECT j.source_job_id,j.id,j.xmin::text,v.id,v.verified_at,j.needs_verification
                FROM jobs j JOIN LATERAL (SELECT * FROM job_versions WHERE job_id=j.id ORDER BY id DESC LIMIT 1) v ON true
                WHERE j.status='ACTIVE'
                """,(r,n)->new Job(r.getString(1),r.getLong(2),r.getString(3),r.getLong(4),r.getObject(5,OffsetDateTime.class),r.getBoolean(6)))
                .stream().collect(Collectors.toMap(Job::key,job->job));
    }

    private static String posting(String id, String content) {
        return """
                {"id":"%s","text":"Software Intern","descriptionPlain":"%s","hostedUrl":"https://jobs.lever.co/getwingapp/%s"}
                """.formatted(id,content,id).strip();
    }
}
