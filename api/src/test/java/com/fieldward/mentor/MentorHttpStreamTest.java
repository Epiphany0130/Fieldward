package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"fieldward.admin.email=", "fieldward.admin.password=", "fieldward.mentor.api-key=", "server.servlet.session.cookie.secure=false"})
class MentorHttpStreamTest extends PostgresIntegrationTest {
    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired PasswordEncoder passwords;
    @Autowired JsonMapper json;
    @MockitoBean MentorModel model;

    @Test void completedReplayRetainsTheSseProtocolOverHttp() throws Exception {
        var fixture = fixture();
        var requestId = UUID.randomUUID();
        db.update("INSERT INTO mentor_turns(conversation_id,request_id,student_message,mentor_reply,status,attempt) VALUES (?,?,'hello','answer','COMPLETED',1)", fixture.conversation(), requestId);
        try {
            var client = login(fixture.email());
            var response = client.send(request(client, fixture.account(), requestId), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(value -> assertThat(value).startsWith("text/event-stream"));
            assertThat(response.body()).contains("event:turn", "event:done", "answer").doesNotContain("event:delta", "event:interrupted");
            assertThat(response.body().indexOf("event:turn")).isLessThan(response.body().indexOf("event:done"));
        } finally { delete(fixture); }
    }

    @Test void interruptedAttemptCanRetryAndSettlesCreditsOnce() throws Exception {
        var fixture = fixture();
        when(model.available()).thenReturn(true);
        var calls = new AtomicInteger();
        doAnswer(invocation -> {
            MentorModel.Delta sink = invocation.getArgument(1);
            if (calls.incrementAndGet() == 1) { sink.accept("partial"); throw new java.io.IOException("provider failed"); }
            sink.accept("recovered"); return null;
        }).when(model).stream(anyList(), any());
        try {
            var client = login(fixture.email());
            var request = request(client, fixture.account(), UUID.randomUUID());
            var first = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(first.body()).contains("event:turn", "event:delta", "partial", "event:interrupted").doesNotContain("event:done");
            assertThat(db.queryForObject("SELECT status FROM mentor_turns WHERE conversation_id=?", String.class, fixture.conversation())).isEqualTo("INTERRUPTED");
            var second = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(second.body()).contains("event:turn", "event:delta", "recovered", "event:done").doesNotContain("event:interrupted");
            assertThat(db.queryForObject("SELECT attempt FROM mentor_turns WHERE conversation_id=?", Integer.class, fixture.conversation())).isEqualTo(2);
            assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'", Integer.class, fixture.account())).isEqualTo(1);
            assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='ACTIVE'", Integer.class, fixture.account())).isZero();
        } finally { delete(fixture); }
    }

    @Test void disconnectedClientInterruptsGenerationAndReleasesCredit() throws Exception {
        var fixture = fixture();
        var generating = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var exited = new CountDownLatch(1);
        boolean submitted = false;
        when(model.available()).thenReturn(true);
        doAnswer(invocation -> {
            try {
                MentorModel.Delta sink = invocation.getArgument(1);
                sink.accept("partial");
                generating.countDown();
                release.await(15, TimeUnit.SECONDS);
                return null;
            } finally { exited.countDown(); }
        }).when(model).stream(anyList(), any());
        try {
            var client = login(fixture.email());
            var httpRequest = request(client, fixture.account(), UUID.randomUUID());
            submitted = true;
            var response = client.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
            try (var body = response.body()) {
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(generating.await(5, TimeUnit.SECONDS)).isTrue();
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            String status;
            do {
                status = db.queryForObject("SELECT status FROM mentor_turns WHERE conversation_id=?", String.class, fixture.conversation());
                if (status.equals("INTERRUPTED")) break;
                Thread.sleep(50);
            } while (System.nanoTime() < deadline);
            assertThat(status).isEqualTo("INTERRUPTED");
            assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='ACTIVE'", Integer.class, fixture.account())).isZero();
            assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'", Integer.class, fixture.account())).isZero();
        } finally {
            release.countDown();
            if (generating.getCount() == 0) assertThat(exited.await(5, TimeUnit.SECONDS)).isTrue();
            // On timeout, keep the isolated fixture rather than delete under a live worker.
            if (submitted) awaitTerminal(fixture);
            delete(fixture);
        }
    }

    private Fixture fixture() {
        String email = UUID.randomUUID() + "@test.invalid";
        long account = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,?,'STUDENT') RETURNING id", Long.class,
                email, "HTTP fixture", passwords.encode("password123"));
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", account);
        long conversation = db.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version,career_onboarding_required) VALUES (?,1,false) RETURNING id", Long.class, account);
        return new Fixture(email, account, conversation);
    }

    private HttpClient login(String email) throws Exception {
        var client = HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(5)).cookieHandler(new CookieManager()).build();
        var token = csrf(client);
        var response = client.send(HttpRequest.newBuilder(uri("/api/auth/login")).timeout(java.time.Duration.ofSeconds(10))
                .header("Content-Type", "application/json").header(token.header(), token.value())
                .POST(HttpRequest.BodyPublishers.ofString("{\"email\":\"" + email + "\",\"password\":\"password123\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return client;
    }

    private HttpRequest request(HttpClient client, long account, UUID requestId) throws Exception {
        var token = csrf(client);
        return HttpRequest.newBuilder(uri("/api/mentor/turns")).timeout(java.time.Duration.ofSeconds(15))
                .header("Content-Type", "application/json").header(token.header(), token.value())
                .POST(HttpRequest.BodyPublishers.ofString("{\"accountId\":\"" + account + "\",\"requestId\":\"" + requestId + "\",\"content\":\"hello\"}"))
                .build();
    }

    private Token csrf(HttpClient client) throws Exception {
        var response = client.send(HttpRequest.newBuilder(uri("/api/auth/csrf")).timeout(java.time.Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
        var token = json.readTree(response.body());
        return new Token(token.path("headerName").asString(), token.path("token").asString());
    }
    private void awaitTerminal(Fixture fixture) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            var states = db.queryForList("SELECT status FROM mentor_turns WHERE conversation_id=?", String.class, fixture.conversation());
            if (!states.isEmpty() && states.stream().noneMatch("STREAMING"::equals)) return;
            Thread.sleep(50);
        }
        throw new AssertionError("Generation did not reach a terminal state");
    }
    private void delete(Fixture fixture) { db.update("DELETE FROM accounts WHERE id=?", fixture.account()); }
    private URI uri(String path) { return URI.create("http://127.0.0.1:" + port + path); }
    private record Fixture(String email, long account, long conversation) { }
    private record Token(String header, String value) { }
}
