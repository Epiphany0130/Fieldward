package com.fieldward.mentor;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;

class MentorStalledProviderTest {
    @Test void cancellationStopsReadFromStalledProvider() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write("data: partial".getBytes());
            exchange.getResponseBody().flush();
            started.countDown();
            try { release.await(10, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            exchange.close();
        });
        server.start();
        var model = new MentorModel(JsonMapper.builder().build(), "http://127.0.0.1:" + server.getAddress().getPort(), "fixture", "fixture");
        var executor = Executors.newSingleThreadExecutor();
        var exited = new CountDownLatch(1);
        try {
            var cancellation = new MentorModel.StreamCancellation();
            var task = executor.submit(() -> { try { model.stream(List.of(), text -> {}, cancellation); } catch (Exception ignored) {} finally { exited.countDown(); } });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(500);
            cancellation.cancel();
            assertThat(exited.await(2, TimeUnit.SECONDS)).as("stalled read exits after cancellation").isTrue();
        } finally { release.countDown(); server.stop(0); executor.shutdownNow(); model.destroy(); }
    }
}
