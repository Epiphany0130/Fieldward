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
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean MentorAsyncStream asyncStream;
    @Autowired MentorTurnMapper mapper;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean MentorGenerationBarrier barrier;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean MentorTurns turns;

    @Test void privateMemoryCannotBeBrowsedOrWrittenButOwnedSourceMaterialsRemainAvailable() throws Exception {
        var fixture = fixture();
        var other = fixture();
        db.update("INSERT INTO mentor_memory_notes(conversation_id,category,body) VALUES (?,'NOTE','private-memory-marker')",fixture.conversation());
        long file = db.queryForObject("""
                INSERT INTO mentor_files(conversation_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes)
                VALUES (?,?,'owned.pdf','application/pdf',?,'fixture',?) RETURNING id
                """,Long.class,fixture.conversation(),UUID.randomUUID(),"a".repeat(64),new byte[]{65});
        var client = login(fixture.email());
        var token = csrf(client);
        var old = client.send(HttpRequest.newBuilder(uri("/api/mentor/memory?beforeNote=10000")).GET().build(),HttpResponse.BodyHandlers.ofString());
        assertThat(old.statusCode()).isEqualTo(404);
        assertThat(old.body()).doesNotContain("private-memory-marker");
        var write = client.send(HttpRequest.newBuilder(uri("/api/mentor/memory/notes")).header("Content-Type","application/json")
                .header(token.header(),token.value()).POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(
                    java.util.Map.of("accountId",Long.toString(fixture.account()),"body","attempted-write")))).build(),HttpResponse.BodyHandlers.ofString());
        assertThat(write.statusCode()).isEqualTo(404);
        assertThat(db.queryForList("SELECT body FROM mentor_memory_notes WHERE conversation_id=?",String.class,fixture.conversation()))
                .containsExactly("private-memory-marker");
        var materials = client.send(HttpRequest.newBuilder(uri("/api/mentor/materials")).GET().build(),HttpResponse.BodyHandlers.ofString());
        assertThat(materials.statusCode()).isEqualTo(200);
        assertThat(materials.body()).contains("owned.pdf","resumes","files").doesNotContain("private-memory-marker","notes","attempted-write");
        assertThat(client.send(HttpRequest.newBuilder(uri("/api/mentor/files/"+file)).GET().build(),HttpResponse.BodyHandlers.ofString()).body()).isEqualTo("A");
        var versions = client.send(HttpRequest.newBuilder(uri("/api/resume/versions")).GET().build(),HttpResponse.BodyHandlers.ofString());
        assertThat(versions.statusCode()).isEqualTo(200);
        String source = "/api/mentor/files/"+file;
        db.update("""
                INSERT INTO mentor_turns(conversation_id,request_id,student_message,mentor_reply,status,attempt,sources)
                VALUES (?,?,'参考资料','请看原件','COMPLETED',1,CAST(? AS jsonb))
                """,fixture.conversation(),UUID.randomUUID(),json.writeValueAsString(java.util.List.of(
                new MentorMemory.Source("S1","owned.pdf",source,"来自我上传的资料"))));
        var history = client.send(HttpRequest.newBuilder(uri("/api/mentor/turns")).GET().build(),HttpResponse.BodyHandlers.ofString());
        assertThat(history.statusCode()).isEqualTo(200);
        assertThat(history.body()).contains(source,"来自我上传的资料").doesNotContain("private-memory-marker");
        var otherClient = login(other.email());
        assertThat(otherClient.send(HttpRequest.newBuilder(uri("/api/mentor/materials")).GET().build(),HttpResponse.BodyHandlers.ofString()).body()).doesNotContain("owned.pdf");
        assertThat(otherClient.send(HttpRequest.newBuilder(uri("/api/mentor/files/"+file)).GET().build(),HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(404);
    }

    @Test void personalForgetRequestGetsAnHonestNoticeWithoutSavingItsContentsOrCallingTheModel() throws Exception {
        var fixture = fixture();
        var client = login(fixture.email());
        var token = csrf(client);
        long side = Long.parseLong(turns.createSide(fixture.account(),"学习").id());
        for (String path : java.util.List.of("/api/mentor/turns","/api/mentor/turns?side="+side)) {
            var request = HttpRequest.newBuilder(uri(path)).header("Content-Type","application/json")
                    .header(token.header(),token.value()).POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(
                        new MentorChatController.StudentMessage(Long.toString(fixture.account()),UUID.randomUUID(),"请忘记我之前说过的测试代号")))).build();
            var response = client.send(request,HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(response.body()).contains("event:notice","尚未开放","没有删除","长期记忆","原始对话","文件","简历版本","逐项确认")
                    .doesNotContain("测试代号","event:turn");
        }
        assertThat(db.queryForObject("SELECT count(*) FROM mentor_turns WHERE conversation_id=?",Integer.class,fixture.conversation())).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM mentor_forget_requests WHERE account_id=?",Integer.class,fixture.account())).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=?",Integer.class,fixture.account())).isZero();
        verify(model,never()).stream(anyList(),any(),any(),any());
    }

    @Test void legacyCitationsExposeOnlyOwnedOriginalsWithStableNumbersInHistoryAndReplay() throws Exception {
        var owner=fixture(); var other=fixture();
        try {
            long origin=originalMessage(owner,"我的原留言：喜欢在图书馆复习。");
            long foreign=originalMessage(other,"other-account-message");
            long linked=note(owner,origin,"NOTE","derived-private-paraphrase");
            long unlinked=note(owner,null,"GOAL","standalone-private-fact");
            long file=db.queryForObject("""
                INSERT INTO mentor_files(conversation_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes)
                VALUES (?,?,'读书.pdf','application/pdf',?,'sample',?) RETURNING id
                """,Long.class,owner.conversation(),UUID.randomUUID(),"f".repeat(64),new byte[]{66});
            String filePath="/api/mentor/files/"+file;
            String originPath="/workspace/messages/"+origin;
            var sources=java.util.List.of(
                new MentorMemory.Source("S1","学生手动保存 · GOAL · 记忆 #"+unlinked,null,"standalone-private-fact"),
                new MentorMemory.Source("S2","资料文件 · 读书.pdf",filePath,"sample"),
                new MentorMemory.Source("S3","主对话留言 · NOTE · 记忆 #"+linked,null,"derived-private-paraphrase"),
                new MentorMemory.Source("S4","主对话 · 消息 #"+foreign,null,"other-account-message"),
                new MentorMemory.Source("S5","简历第 1 版","/resume/final?version=1","我的简历"),
                new MentorMemory.Source("S6","不能访问的原件","/api/mentor/files/9223372036854775807","inaccessible-file"),
                new MentorMemory.Source("S7","其他链接","https://example.invalid/","unknown-source"));
            var id=UUID.randomUUID();
            db.update("""
                INSERT INTO mentor_turns(conversation_id,request_id,student_message,mentor_reply,status,attempt,sources)
                VALUES (?,?,'hello','资料[S2]、留言[S3]和简历[S5]；旧引用[S1][S4][S6][S7]','COMPLETED',1,CAST(? AS jsonb))
                """,owner.conversation(),id,json.writeValueAsString(sources));
            var client=login(owner.email());
            var history=client.send(HttpRequest.newBuilder(uri("/api/mentor/turns")).GET().build(),HttpResponse.BodyHandlers.ofString());
            var replay=client.send(request(client,owner.account(),id),HttpResponse.BodyHandlers.ofString());
            for (var response:java.util.List.of(history,replay)) {
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.body()).contains("资料[S2]","留言[S3]","简历[S5]",filePath,originPath,"/resume/final?version=1")
                    .doesNotContain("standalone-private-fact","derived-private-paraphrase","other-account-message","记忆 #",
                        "inaccessible-file","unknown-source","[S1]","[S4]","[S6]","[S7]");
            }
            var apiPath="/api/mentor/turns/"+origin+"/source";
            assertThat(client.send(HttpRequest.newBuilder(uri(apiPath)).GET().build(),HttpResponse.BodyHandlers.ofString()).body())
                .contains("我的原留言").doesNotContain("derived-private-paraphrase");
            assertThat(login(other.email()).send(HttpRequest.newBuilder(uri(apiPath)).GET().build(),HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(404);
            assertThat(client.send(HttpRequest.newBuilder(uri(filePath)).GET().build(),HttpResponse.BodyHandlers.ofString()).body()).isEqualTo("B");
            assertThat(client.send(HttpRequest.newBuilder(uri("/api/workspace")).GET().build(),HttpResponse.BodyHandlers.ofString()).body()).doesNotContain("standalone-private-fact");
            assertThat(db.queryForObject("SELECT sources::text FROM mentor_turns WHERE request_id=?",String.class,id)).contains("standalone-private-fact","derived-private-paraphrase");
        } finally {delete(owner);delete(other);}
    }

    @Test void freshSseUsesBackgroundFactsWithoutPublishingPrivateCitations() throws Exception {
        var owner=fixture();
        try {
            long origin=originalMessage(owner,"我喜欢用借阅例子。");
            note(owner,origin,"PREFERENCE","derived-teaching-fact");
            note(owner,null,"NOTE","derived-teaching-fact");
            note(owner,null,"GOAL","private-background-token");
            when(model.available()).thenReturn(true);
            var prompt=new java.util.concurrent.atomic.AtomicReference<String>();
            doAnswer(call->{
                java.util.List<MentorModel.Message> messages=call.getArgument(0);
                prompt.set(messages.toString());
                ((MentorModel.Delta)call.getArgument(1)).accept("可以继续用你提过的借阅例子。");
                return null;
            }).when(model).stream(anyList(),any(),any(),any());
            var client=login(owner.email());
            var result=client.send(request(client,owner.account(),UUID.randomUUID()),HttpResponse.BodyHandlers.ofString());
            assertThat(prompt.get()).contains("private-background-token","我喜欢用借阅例子").doesNotContain("记忆 #","学生手动保存","PREFERENCE");
            assertThat(result.body()).contains("event:done","借阅例子","/workspace/messages/"+origin)
                .doesNotContain("记忆 #","private-background-token","derived-teaching-fact","PREFERENCE","学生手动保存");
        } finally {delete(owner);}
    }

    private long originalMessage(Fixture owner,String text) {
        return db.queryForObject("""
            INSERT INTO mentor_turns(conversation_id,request_id,student_message,mentor_reply,status,attempt)
            VALUES (?,?,?,'继续','COMPLETED',1) RETURNING id
            """,Long.class,owner.conversation(),UUID.randomUUID(),text);
    }
    private long note(Fixture owner,Long source,String category,String body) {
        return db.queryForObject("INSERT INTO mentor_memory_notes(conversation_id,source_turn_id,category,body) VALUES (?,?,?,?) RETURNING id",
            Long.class,owner.conversation(),source,category,body);
    }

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
        }).when(model).stream(anyList(), any(), any(), any());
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
        when(model.available()).thenReturn(true);
        doAnswer(invocation -> {
            try {
                MentorModel.Delta sink = invocation.getArgument(1);
                sink.accept("partial");
                generating.countDown();
                release.await(15, TimeUnit.SECONDS);
                return null;
            } finally { exited.countDown(); }
        }).when(model).stream(anyList(), any(), any(), any());
        try {
            var client = login(fixture.email());
            var response = client.send(request(client, fixture.account(), UUID.randomUUID()), HttpResponse.BodyHandlers.ofInputStream());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(generating.await(5, TimeUnit.SECONDS)).isTrue();
            response.body().close();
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
            delete(fixture);
        }
    }

    @Test void invalidatedGenerationDoesNotSendLaterChunksOrComplete() throws Exception {
        String email = UUID.randomUUID() + "@test.invalid";
        long account = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,?,'STUDENT') RETURNING id", Long.class,
                email, "HTTP fixture", passwords.encode("password123"));
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", account);
        long conversation = db.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version,career_onboarding_required) VALUES (?,1,false) RETURNING id", Long.class, account);
        var firstChunk = new CountDownLatch(1);
        var continueGeneration = new CountDownLatch(1);
        when(model.available()).thenReturn(true);
        doAnswer(invocation -> {
            MentorModel.Delta sink = invocation.getArgument(1);
            sink.accept("first");
            firstChunk.countDown();
            if (!continueGeneration.await(10, TimeUnit.SECONDS)) throw new AssertionError("generation timed out");
            sink.accept("stale-secret");
            return null;
        }).when(model).stream(anyList(), any(), any(), any());
        try {
            var client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
            var csrf = client.send(HttpRequest.newBuilder(uri("/api/auth/csrf")).GET().build(), HttpResponse.BodyHandlers.ofString());
            var token = json.readTree(csrf.body());
            var login = client.send(HttpRequest.newBuilder(uri("/api/auth/login"))
                    .header("Content-Type", "application/json").header(token.path("headerName").asString(), token.path("token").asString())
                    .POST(HttpRequest.BodyPublishers.ofString("{\"email\":\"" + email + "\",\"password\":\"password123\"}")).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(login.statusCode()).as(login.body()).isEqualTo(200);
            csrf = client.send(HttpRequest.newBuilder(uri("/api/auth/csrf")).GET().build(), HttpResponse.BodyHandlers.ofString());
            token = json.readTree(csrf.body());
            var response = client.sendAsync(HttpRequest.newBuilder(uri("/api/mentor/turns"))
                    .header("Content-Type", "application/json").header(token.path("headerName").asString(), token.path("token").asString())
                    .POST(HttpRequest.BodyPublishers.ofString("{\"accountId\":\"" + account + "\",\"requestId\":\"" + UUID.randomUUID() + "\",\"content\":\"hello\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertThat(firstChunk.await(10, TimeUnit.SECONDS)).isTrue();
            db.update("UPDATE mentor_main_conversations SET generation_epoch=generation_epoch+1 WHERE id=?", conversation);
            continueGeneration.countDown();
            var result = response.get(10, TimeUnit.SECONDS);
            assertThat(result.statusCode()).isEqualTo(200);
            assertThat(result.body()).contains("event:turn", "first").doesNotContain("stale-secret", "event:done");
            assertThat(db.queryForObject("SELECT status FROM mentor_turns WHERE conversation_id=?", String.class, conversation)).isEqualTo("INTERRUPTED");
        } finally {
            continueGeneration.countDown();
            db.update("DELETE FROM accounts WHERE id=?", account);
        }
    }

    @Test void completionSurvivesHeartbeatWhileItsTransactionIsFinishing() throws Exception {
        var fixture = fixture();
        var completed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(model.available()).thenReturn(true);
        doAnswer(invocation -> { ((MentorModel.Delta) invocation.getArgument(1)).accept("answer"); return null; })
                .when(model).stream(anyList(), any(), any(), any());
        doAnswer(invocation -> {
            var result = invocation.callRealMethod();
            completed.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("completion timed out");
            return result;
        }).when(turns).complete(any(), anyString(), anyList());
        try {
            var client = login(fixture.email());
            var response = client.sendAsync(request(client, fixture.account(), UUID.randomUUID()), HttpResponse.BodyHandlers.ofString());
            assertThat(completed.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(4000);
            release.countDown();
            assertThat(response.get(10, TimeUnit.SECONDS).body()).contains("event:done", "answer");
        } finally { release.countDown(); delete(fixture); }
    }

    @Test void timedOutGenerationReleasesCredit() throws Exception {
        var fixture = fixture();
        var started = new CountDownLatch(1);
        var exited = new CountDownLatch(1);
        when(model.available()).thenReturn(true);
        doAnswer(invocation -> {
            try { started.countDown(); new CountDownLatch(1).await(); return null; }
            finally { exited.countDown(); }
        }).when(model).stream(anyList(), any(), any(), any());
        org.springframework.test.util.ReflectionTestUtils.setField(asyncStream, "timeoutMs", 1000L);
        try {
            var client = login(fixture.email());
            var response = client.sendAsync(request(client, fixture.account(), UUID.randomUUID()), HttpResponse.BodyHandlers.ofString());
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            response.get(10, TimeUnit.SECONDS);
            assertThat(exited.await(5, TimeUnit.SECONDS)).isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline && !"INTERRUPTED".equals(db.queryForObject("SELECT status FROM mentor_turns WHERE conversation_id=?", String.class, fixture.conversation()))) Thread.sleep(50);
            assertThat(db.queryForObject("SELECT status FROM mentor_turns WHERE conversation_id=?", String.class, fixture.conversation())).isEqualTo("INTERRUPTED");
            assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=? AND status='ACTIVE'", Integer.class, fixture.account())).isZero();
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(asyncStream, "timeoutMs", 60000L);
            delete(fixture);
        }
    }

    @Test void oldAttemptCannotWriteAfterRetry() throws Exception {
        var fixture = fixture();
        var firstReady = new CountDownLatch(1);
        var resumeFirst = new CountDownLatch(1);
        var calls = new AtomicInteger();
        when(model.available()).thenReturn(true);
        doAnswer(invocation -> {
            MentorModel.Delta sink = invocation.getArgument(1);
            if (calls.incrementAndGet() == 1) {
                sink.accept("first"); firstReady.countDown();
                if (!resumeFirst.await(10, TimeUnit.SECONDS)) throw new AssertionError("first attempt timed out");
                sink.accept("old-attempt-secret");
            } else { sink.accept("new-attempt"); }
            return null;
        }).when(model).stream(anyList(), any(), any(), any());
        try {
            var client = login(fixture.email());
            var requestId = UUID.randomUUID();
            var httpRequest = request(client, fixture.account(), requestId);
            var old = client.sendAsync(httpRequest, HttpResponse.BodyHandlers.ofString());
            assertThat(firstReady.await(5, TimeUnit.SECONDS)).isTrue();
            var turn = mapper.find(fixture.conversation(), null, requestId.toString());
            turns.interrupt(turn);
            var retry = client.send(httpRequest, HttpResponse.BodyHandlers.ofString());
            assertThat(retry.body()).contains("new-attempt", "event:done");
            resumeFirst.countDown();
            assertThat(old.get(10, TimeUnit.SECONDS).body()).doesNotContain("old-attempt-secret", "event:done");
            assertThat(db.queryForObject("SELECT attempt FROM mentor_turns WHERE conversation_id=?", Integer.class, fixture.conversation())).isEqualTo(2);
        } finally { resumeFirst.countDown(); delete(fixture); }
    }

    @Test void timeoutCancelsRealStalledProvider() throws Exception {
        var fixture = fixture();
        var provider = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var providerStarted = new CountDownLatch(1);
        var releaseProvider = new CountDownLatch(1);
        var upstreamExited = new CountDownLatch(1);
        provider.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write("data: partial".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            providerStarted.countDown();
            try { releaseProvider.await(10, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            exchange.close();
        });
        provider.start();
        var real = new MentorModel(json, "http://127.0.0.1:" + provider.getAddress().getPort(), "fixture", "fixture");
        when(model.available()).thenReturn(true);
        doAnswer(invocation -> {
            try { real.stream(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3)); }
            finally { upstreamExited.countDown(); }
            return null;
        }).when(model).stream(anyList(), any(), any(), any());
        org.springframework.test.util.ReflectionTestUtils.setField(asyncStream, "timeoutMs", 2000L);
        try {
            var client = login(fixture.email());
            var response = client.sendAsync(request(client, fixture.account(), UUID.randomUUID()), HttpResponse.BodyHandlers.ofString());
            assertThat(providerStarted.await(5, TimeUnit.SECONDS)).isTrue();
            response.get(5, TimeUnit.SECONDS);
            assertThat(upstreamExited.await(3, TimeUnit.SECONDS)).isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline && !"INTERRUPTED".equals(db.queryForObject("SELECT status FROM mentor_turns WHERE conversation_id=?", String.class, fixture.conversation()))) Thread.sleep(20);
            assertThat(db.queryForObject("SELECT status FROM mentor_turns WHERE conversation_id=?", String.class, fixture.conversation())).isEqualTo("INTERRUPTED");
            assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'", Integer.class, fixture.account())).isZero();
        } finally {
            releaseProvider.countDown(); provider.stop(0); real.destroy();
            org.springframework.test.util.ReflectionTestUtils.setField(asyncStream, "timeoutMs", 60000L); delete(fixture);
        }
    }

    @Test void replayRemainsValidWhenHeartbeatFallsBetweenFrames() throws Exception {
        var fixture = fixture();
        var id = UUID.randomUUID();
        db.update("INSERT INTO mentor_turns(conversation_id,request_id,student_message,mentor_reply,status,attempt) VALUES (?,?,'hello','answer','COMPLETED',1)", fixture.conversation(), id);
        var calls = new AtomicInteger();
        doAnswer(invocation -> {
            if (calls.incrementAndGet() == 2) Thread.sleep(4000);
            return invocation.callRealMethod();
        }).when(turns).view(any());
        try {
            var client = login(fixture.email());
            var result = client.send(request(client, fixture.account(), id), HttpResponse.BodyHandlers.ofString());
            assertThat(result.body()).contains("event:turn", "event:done", "answer");
        } finally { delete(fixture); }
    }

    @Test void timeoutWhileCompletionAwaitsLockCannotPersistOrConsume() throws Exception {
        var fixture = fixture();
        var first = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var lockHeld = new CountDownLatch(1);
        var releaseLock = new CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        when(model.available()).thenReturn(true);
        doAnswer(invocation -> {
            ((MentorModel.Delta) invocation.getArgument(1)).accept("answer");
            first.countDown();
            resume.await(10, TimeUnit.SECONDS);
            return null;
        }).when(model).stream(anyList(), any(), any(), any());
        org.springframework.test.util.ReflectionTestUtils.setField(asyncStream, "timeoutMs", 2000L);
        try {
            var client = login(fixture.email());
            var response = client.sendAsync(request(client, fixture.account(), UUID.randomUUID()), HttpResponse.BodyHandlers.ofString());
            assertThat(first.await(5, TimeUnit.SECONDS)).isTrue();
            var locked = executor.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(status -> {
                db.queryForObject("SELECT id FROM mentor_main_conversations WHERE id=? FOR UPDATE", Long.class, fixture.conversation());
                lockHeld.countDown();
                try { releaseLock.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new RuntimeException(e); }
                return null;
            }));
            assertThat(lockHeld.await(5, TimeUnit.SECONDS)).isTrue();
            resume.countDown();
            response.get(5, TimeUnit.SECONDS);
            releaseLock.countDown(); locked.get(5, TimeUnit.SECONDS);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline && !"INTERRUPTED".equals(db.queryForObject("SELECT status FROM mentor_turns WHERE conversation_id=?", String.class, fixture.conversation()))) Thread.sleep(20);
            assertThat(db.queryForObject("SELECT status FROM mentor_turns WHERE conversation_id=?", String.class, fixture.conversation())).isEqualTo("INTERRUPTED");
            assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'", Integer.class, fixture.account())).isZero();
        } finally { releaseLock.countDown(); resume.countDown(); executor.shutdownNow(); org.springframework.test.util.ReflectionTestUtils.setField(asyncStream, "timeoutMs", 60000L); Thread.sleep(100); delete(fixture); }
    }

    @Test void timeoutWhileSettlementAwaitsCreditLockRespondsPromptly() throws Exception {
        var fixture = fixture();
        var first = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var lockHeld = new CountDownLatch(1);
        var releaseLock = new CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        when(model.available()).thenReturn(true);
        doAnswer(invocation -> {
            ((MentorModel.Delta) invocation.getArgument(1)).accept("answer");
            first.countDown();
            resume.await(10, TimeUnit.SECONDS);
            return null;
        }).when(model).stream(anyList(), any(), any(), any());
        org.springframework.test.util.ReflectionTestUtils.setField(asyncStream, "timeoutMs", 2000L);
        try {
            var client = login(fixture.email());
            var response = client.sendAsync(request(client, fixture.account(), UUID.randomUUID()), HttpResponse.BodyHandlers.ofString());
            assertThat(first.await(5, TimeUnit.SECONDS)).isTrue();
            var locked = executor.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(status -> {
                db.queryForObject("SELECT account_id FROM credit_accounts WHERE account_id=? FOR UPDATE", Long.class, fixture.account());
                lockHeld.countDown();
                try { releaseLock.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new RuntimeException(e); }
                return null;
            }));
            assertThat(lockHeld.await(5, TimeUnit.SECONDS)).isTrue();
            resume.countDown();
            response.get(5, TimeUnit.SECONDS);
            releaseLock.countDown(); locked.get(5, TimeUnit.SECONDS);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline && !"INTERRUPTED".equals(db.queryForObject("SELECT status FROM mentor_turns WHERE conversation_id=?", String.class, fixture.conversation()))) Thread.sleep(20);
            assertThat(db.queryForObject("SELECT status FROM mentor_turns WHERE conversation_id=?", String.class, fixture.conversation())).isEqualTo("INTERRUPTED");
            assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'", Integer.class, fixture.account())).isZero();
        } finally { releaseLock.countDown(); resume.countDown(); executor.shutdownNow(); org.springframework.test.util.ReflectionTestUtils.setField(asyncStream, "timeoutMs", 60000L); Thread.sleep(100); delete(fixture); }
    }

    @Test void cancellationRollsBackCompletionEvenWhenDatabaseWorkIgnoresInterrupt() throws Exception {
        var fixture = fixture();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(model.available()).thenReturn(true);
        doAnswer(invocation -> { ((MentorModel.Delta) invocation.getArgument(1)).accept("answer"); return null; }).when(model).stream(anyList(), any(), any(), any());
        doAnswer(invocation -> {
            entered.countDown();
            boolean done = false;
            while (!done) try { done = release.await(10, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            Thread.interrupted();
            return invocation.callRealMethod();
        }).when(turns).complete(any(), anyString(), anyList());
        org.springframework.test.util.ReflectionTestUtils.setField(asyncStream, "timeoutMs", 2000L);
        try {
            var client = login(fixture.email());
            var response = client.sendAsync(request(client, fixture.account(), UUID.randomUUID()), HttpResponse.BodyHandlers.ofString());
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            response.get(5, TimeUnit.SECONDS);
            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline && !"INTERRUPTED".equals(db.queryForObject("SELECT status FROM mentor_turns WHERE conversation_id=?", String.class, fixture.conversation()))) Thread.sleep(20);
            assertThat(db.queryForObject("SELECT status FROM mentor_turns WHERE conversation_id=?", String.class, fixture.conversation())).isEqualTo("INTERRUPTED");
            assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'", Integer.class, fixture.account())).isZero();
        } finally { release.countDown(); org.springframework.test.util.ReflectionTestUtils.setField(asyncStream, "timeoutMs", 60000L); Thread.sleep(100); delete(fixture); }
    }

    @Test void completedReplayKeepsTheEpochFromItsClaim() {
        var fixture = fixture();
        var id = UUID.randomUUID();
        db.update("INSERT INTO mentor_turns(conversation_id,request_id,student_message,mentor_reply,status,attempt) VALUES (?,?,'hello','answer','COMPLETED',1)", fixture.conversation(), id);
        try {
            var claim = turns.claimStream(fixture.account(), null, id.toString(), "hello", false);
            db.update("UPDATE mentor_main_conversations SET generation_epoch=generation_epoch+1 WHERE id=?", fixture.conversation());
            assertThat(claim.epoch()).isZero();
            assertThat(claim.turn().mentorReply()).isEqualTo("answer");
        } finally { delete(fixture); }
    }

    @Test void replayClaimedBeforeInvalidationCannotExposeOldReply() throws Exception {
        var fixture = fixture();
        var id = UUID.randomUUID();
        db.update("INSERT INTO mentor_turns(conversation_id,request_id,student_message,mentor_reply,status,attempt) VALUES (?,?,'hello','old-secret','COMPLETED',1)", fixture.conversation(), id);
        var claimed = new CountDownLatch(1);
        var continueOpen = new CountDownLatch(1);
        doAnswer(invocation -> {
            claimed.countDown();
            if (!continueOpen.await(10, TimeUnit.SECONDS)) throw new AssertionError("open timed out");
            return invocation.callRealMethod();
        }).when(asyncStream).open(any(), any(), any());
        try {
            var client = login(fixture.email());
            var response = client.sendAsync(request(client, fixture.account(), id), HttpResponse.BodyHandlers.ofString());
            assertThat(claimed.await(5, TimeUnit.SECONDS)).isTrue();
            db.update("UPDATE mentor_main_conversations SET generation_epoch=generation_epoch+1 WHERE id=?", fixture.conversation());
            continueOpen.countDown();
            assertThat(response.get(10, TimeUnit.SECONDS).body()).doesNotContain("old-secret");
        } finally { continueOpen.countDown(); delete(fixture); }
    }

    @Test void timeoutIsNotBlockedByGuardWaitingForDatabaseLock() throws Exception {
        var fixture = fixture();
        var first = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var lockHeld = new CountDownLatch(1);
        var releaseLock = new CountDownLatch(1);
        var modelExited = new CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        when(model.available()).thenReturn(true);
        doAnswer(invocation -> {
            try {
                MentorModel.Delta sink = invocation.getArgument(1);
                sink.accept("first"); first.countDown();
                if (!resume.await(10, TimeUnit.SECONDS)) throw new AssertionError("model timed out");
                sink.accept("must-not-arrive"); return null;
            } finally { modelExited.countDown(); }
        }).when(model).stream(anyList(), any(), any(), any());
        org.springframework.test.util.ReflectionTestUtils.setField(asyncStream, "timeoutMs", 2000L);
        try {
            var client = login(fixture.email());
            var response = client.sendAsync(request(client, fixture.account(), UUID.randomUUID()), HttpResponse.BodyHandlers.ofString());
            assertThat(first.await(5, TimeUnit.SECONDS)).isTrue();
            var locked = executor.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(status -> {
                db.queryForObject("SELECT id FROM mentor_main_conversations WHERE id=? FOR UPDATE", Long.class, fixture.conversation());
                lockHeld.countDown();
                try { if (!releaseLock.await(8, TimeUnit.SECONDS)) throw new AssertionError("lock timed out"); }
                catch (InterruptedException e) { throw new RuntimeException(e); }
                return null;
            }));
            assertThat(lockHeld.await(5, TimeUnit.SECONDS)).isTrue();
            resume.countDown();
            assertThat(response.get(5, TimeUnit.SECONDS).body()).doesNotContain("must-not-arrive");
            assertThat(modelExited.await(5, TimeUnit.SECONDS)).isTrue();
            releaseLock.countDown(); locked.get(5, TimeUnit.SECONDS);
        } finally {
            releaseLock.countDown(); resume.countDown(); executor.shutdownNow();
            org.springframework.test.util.ReflectionTestUtils.setField(asyncStream, "timeoutMs", 60000L);
            Thread.sleep(100);
            delete(fixture);
        }
    }

    @Test void stalledSocketDoesNotHoldGuardAndDropsBytesAfterInvalidation() throws Exception {
        var fixture = fixture();
        var id = UUID.randomUUID();
        long file = db.queryForObject("""
            INSERT INTO mentor_files(conversation_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes)
            VALUES (?,?,'large.pdf','application/pdf',?,'fixture',?) RETURNING id
            """, Long.class,fixture.conversation(),UUID.randomUUID(),"e".repeat(64),new byte[]{65});
        String sources = json.writeValueAsString(java.util.List.of(java.util.Map.of("id", "S1", "label", "large.pdf",
                "href", "/api/mentor/files/"+file, "excerpt", "x".repeat(8_000_000) + "end-secret-marker")));
        db.update("INSERT INTO mentor_turns(conversation_id,request_id,student_message,mentor_reply,status,attempt,sources) VALUES (?,?,'hello','answer','COMPLETED',1,CAST(? AS jsonb))", fixture.conversation(), id, sources);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var client = login(fixture.email());
            var token = csrf(client);
            var manager = (CookieManager) client.cookieHandler().orElseThrow();
            String cookie = manager.getCookieStore().getCookies().stream().map(c -> c.getName() + "=" + c.getValue()).collect(java.util.stream.Collectors.joining("; "));
            String jsonBody = "{\"accountId\":\"" + fixture.account() + "\",\"requestId\":\"" + id + "\",\"content\":\"hello\"}";
            try (var socket = new java.net.Socket()) {
                socket.setReceiveBufferSize(1024);
                socket.connect(new java.net.InetSocketAddress("127.0.0.1", port));
                socket.setSoTimeout(15000);
                String headers = "POST /api/mentor/turns HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\nContent-Type: application/json\r\nCookie: " + cookie + "\r\n" + token.header() + ": " + token.value() + "\r\nContent-Length: " + jsonBody.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + "\r\n\r\n";
                socket.getOutputStream().write((headers + jsonBody).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                socket.getOutputStream().flush();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                int previous = -1, stable = 0;
                while (System.nanoTime() < deadline && stable < 10) {
                    int calls = (int) mockingDetails(barrier).getInvocations().stream().filter(i -> i.getMethod().getName().equals("withCurrentAttempt")).count();
                    if (calls > 0 && calls == previous) stable++; else stable = 0;
                    previous = calls;
                    Thread.sleep(100);
                }
                assertThat(stable).as("output stalls while the socket is not read").isGreaterThanOrEqualTo(10);
                var invalidated = executor.submit(() -> db.update("UPDATE mentor_main_conversations SET generation_epoch=generation_epoch+1 WHERE id=?", fixture.conversation()));
                assertThat(invalidated.get(5, TimeUnit.SECONDS)).isEqualTo(1);
                var output = new java.io.ByteArrayOutputStream();
                socket.getInputStream().transferTo(output);
                assertThat(output.toString(java.nio.charset.StandardCharsets.UTF_8)).doesNotContain("end-secret-marker");
            }
        } finally { executor.shutdownNow(); delete(fixture); }
    }

    @Test void providerFailureWaitsForPendingHeartbeatBeforeInterruptedEvent() throws Exception {
        var fixture = fixture();
        var started = new CountDownLatch(1);
        var failProvider = new CountDownLatch(1);
        var lockHeld = new CountDownLatch(1);
        var releaseLock = new CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        when(model.available()).thenReturn(true);
        doAnswer(invocation -> {
            ((MentorModel.Delta) invocation.getArgument(1)).accept("first");
            started.countDown();
            if (!failProvider.await(10, TimeUnit.SECONDS)) throw new AssertionError("model timed out");
            throw new java.io.IOException("provider failure");
        }).when(model).stream(anyList(), any(), any(), any());
        try {
            var client = login(fixture.email());
            var response = client.sendAsync(request(client, fixture.account(), UUID.randomUUID()), HttpResponse.BodyHandlers.ofString());
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            int before = (int) mockingDetails(barrier).getInvocations().stream().filter(i -> i.getMethod().getName().equals("withCurrentAttempt")).count();
            var locked = executor.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(status -> {
                db.queryForObject("SELECT id FROM mentor_main_conversations WHERE id=? FOR UPDATE", Long.class, fixture.conversation());
                lockHeld.countDown();
                try { if (!releaseLock.await(10, TimeUnit.SECONDS)) throw new AssertionError("lock timed out"); }
                catch (InterruptedException e) { throw new RuntimeException(e); }
                return null;
            }));
            assertThat(lockHeld.await(5, TimeUnit.SECONDS)).isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            while (System.nanoTime() < deadline && mockingDetails(barrier).getInvocations().stream().filter(i -> i.getMethod().getName().equals("withCurrentAttempt")).count() <= before) Thread.sleep(50);
            assertThat(mockingDetails(barrier).getInvocations().stream().filter(i -> i.getMethod().getName().equals("withCurrentAttempt")).count()).isGreaterThan(before);
            failProvider.countDown();
            Thread.sleep(500);
            releaseLock.countDown(); locked.get(5, TimeUnit.SECONDS);
            assertThat(response.get(10, TimeUnit.SECONDS).body()).contains("event:interrupted").doesNotContain("event:done");
        } finally { failProvider.countDown(); releaseLock.countDown(); executor.shutdownNow(); Thread.sleep(100); delete(fixture); }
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
    private void delete(Fixture fixture) { db.update("DELETE FROM accounts WHERE id=?", fixture.account()); }
    private URI uri(String path) { return URI.create("http://127.0.0.1:" + port + path); }
    private record Fixture(String email, long account, long conversation) { }
    private record Token(String header, String value) { }
}
