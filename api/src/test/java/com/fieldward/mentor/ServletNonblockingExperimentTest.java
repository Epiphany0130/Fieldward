package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

/** Standalone transport experiment; it is not wired to the Mentor endpoint. */
class ServletNonblockingExperimentTest extends PostgresIntegrationTest {
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path baseDir;
    @Autowired JdbcTemplate db;
    @Autowired MentorGenerationBarrier barrier;
    @Autowired PlatformTransactionManager transactions;

    @Test void backpressureDoesNotHoldDatabaseLockAndResumedWriteRechecksEpoch() throws Exception {
        long account = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,?,'fixture','STUDENT') RETURNING id", Long.class, UUID.randomUUID()+"@test.invalid", "servlet experiment");
        db.update("INSERT INTO resume_versions(account_id,version,draft_revision,content) VALUES (?,1,1,'{}')", account);
        long conversation = db.queryForObject("INSERT INTO mentor_main_conversations(account_id,first_resume_version) VALUES (?,1) RETURNING id", Long.class, account);
        var blocked = new CountDownLatch(1);
        var stale = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        var tomcat = new Tomcat();
        tomcat.setBaseDir(baseDir.toString());
        tomcat.setPort(0);
        tomcat.getConnector();
        var context = tomcat.addContext("", null);
        var servlet = Tomcat.addServlet(context, "experiment", new HttpServlet() {
            @Override protected void doGet(HttpServletRequest request, HttpServletResponse response) throws java.io.IOException {
                response.setContentType("text/event-stream");
                AsyncContext async = request.startAsync(); async.setTimeout(15000);
                ServletOutputStream output = response.getOutputStream();
                output.setWriteListener(new WriteListener() {
                    final byte[] chunk = new byte[8192];
                    @Override public void onWritePossible() {
                        try {
                            while (output.isReady()) {
                                if (!barrier.withCurrentEpoch(conversation, 0, () -> { output.write(chunk); output.flush(); })) {
                                    stale.countDown(); async.complete(); return;
                                }
                            }
                            blocked.countDown();
                        } catch (Throwable error) { failure.set(error); async.complete(); }
                    }
                    @Override public void onError(Throwable error) { failure.set(error); async.complete(); }
                });
            }
        });
        servlet.setAsyncSupported(true); context.addServletMappingDecoded("/experiment", "experiment");
        try {
            tomcat.start();
            try (var socket = new Socket("127.0.0.1", tomcat.getConnector().getLocalPort())) {
                socket.setSoTimeout(15000);
                socket.getOutputStream().write("GET /experiment HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
                assertThat(blocked.await(10, TimeUnit.SECONDS)).as("Tomcat reached nonblocking backpressure").isTrue();
                var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
                try {
                    var invalidated = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> barrier.invalidate(conversation)));
                    assertThat(invalidated.get(5, TimeUnit.SECONDS)).isEqualTo(1L);
                } finally { executor.shutdownNow(); }
                socket.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
                assertThat(stale.await(5, TimeUnit.SECONDS)).as("resumed callback rejects stale epoch").isTrue();
                assertThat(failure.get()).isNull();
            }
        } finally {
            tomcat.stop(); tomcat.destroy();
            db.update("DELETE FROM accounts WHERE id=?", account);
        }
    }
}
