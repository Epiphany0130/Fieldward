package com.fieldward.jobs;

import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;

class LeverJobSourceTest {
    @Test void mapsInternshipsAndPreservesSourceLinkAndDescription() {
        var urls = new ArrayList<String>();
        var source = new LeverJobSource(new JsonMapper(), uri -> {
            urls.add(uri.toString());
            return """
                [{"id":"abc","text":"AI & Tech Internship Program","descriptionPlain":"Build software.","hostedUrl":"https://jobs.lever.co/getwingapp/abc","categories":{"location":"Shanghai"}},
                 {"id":"def","text":"Senior Engineer","descriptionPlain":"Senior role","hostedUrl":"https://jobs.lever.co/getwingapp/def"}]
                """;
        });
        var batch = source.fetchChanges(null);
        assertThat(urls).containsExactly("https://api.lever.co/v0/postings/getwingapp?mode=json&skip=0&limit=100");
        assertThat(batch.jobs()).hasSize(1);
        assertThat(batch.jobs().getFirst().sourceUrl()).isEqualTo("https://jobs.lever.co/getwingapp/abc");
        assertThat(batch.jobs().getFirst().requirements()).contains("Build software.").contains("Shanghai");
    }
    @Test void malformedOrUntrustedResponseFailsTheWholeBatch() {
        var source = new LeverJobSource(new JsonMapper(), uri -> "[{\"id\":\"1\",\"text\":\"Intern\",\"descriptionPlain\":\"work\",\"hostedUrl\":\"https://evil.example/1\"}]");
        assertThatThrownBy(() -> source.fetchChanges(null)).isInstanceOf(IllegalStateException.class);
        var malformed = new LeverJobSource(new JsonMapper(), uri -> "{}");
        assertThatThrownBy(() -> malformed.fetchChanges(null)).isInstanceOf(IllegalStateException.class);
    }
    @Test void multiPageResultsDoNotTriggerSnapshotClosure() {
        String fullPage = "[" + ("{\"id\":\"x\",\"text\":\"Senior Engineer\"},".repeat(99)) + "{\"id\":\"x\",\"text\":\"Senior Engineer\"}]";
        var count = new java.util.concurrent.atomic.AtomicInteger();
        var source = new LeverJobSource(new JsonMapper(), uri -> count.getAndIncrement() == 0 ? fullPage : "[]");
        assertThat(source.fetchChanges(null).completeSnapshot()).isFalse();
        assertThat(count.get()).isEqualTo(2);
        var neverEnds = new LeverJobSource(new JsonMapper(), uri -> fullPage);
        assertThatThrownBy(() -> neverEnds.fetchChanges(null)).isInstanceOf(IllegalStateException.class);
    }
    @Test void acceptsDescriptionProvidedOnlyAsLists() {
        var source = new LeverJobSource(new JsonMapper(), uri -> "[{\"id\":\"1\",\"text\":\"Intern\",\"hostedUrl\":\"https://jobs.lever.co/getwingapp/1\",\"lists\":[{\"text\":\"Requirements\",\"content\":\"<li>Java</li>\"}]}]");
        assertThat(source.fetchChanges(null).jobs().getFirst().requirements()).contains("Java");
    }
    @Test void httpRejectsErrorAndOversizedBodyAndTimesOutStalledBody() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var release = new java.util.concurrent.CountDownLatch(1);
        server.createContext("/error", exchange -> { exchange.sendResponseHeaders(429, -1); exchange.close(); });
        server.createContext("/large", exchange -> { exchange.sendResponseHeaders(200, 2_000_001); try (var body = exchange.getResponseBody()) { body.write(new byte[2_000_001]); } });
        server.createContext("/stall", exchange -> { exchange.sendResponseHeaders(200, 100); try (var body = exchange.getResponseBody()) { body.write(1); body.flush(); release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } });
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            assertThatThrownBy(() -> LeverJobSource.get(java.net.URI.create(base + "/error"), java.time.Duration.ofSeconds(2))).isInstanceOf(Exception.class);
            assertThatThrownBy(() -> LeverJobSource.get(java.net.URI.create(base + "/large"), java.time.Duration.ofSeconds(2))).isInstanceOf(Exception.class);
            var workerDone = new java.util.concurrent.CountDownLatch(1);
            assertThatThrownBy(() -> LeverJobSource.get(java.net.URI.create(base + "/stall"), java.time.Duration.ofMillis(300), workerDone)).isInstanceOf(java.util.concurrent.TimeoutException.class);
            assertThat(workerDone.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        } finally { release.countDown(); server.stop(0); }
    }
    @Test void preservesAdditionalTextAndDoesNotInferClosureFromShortPage() {
        var source = new LeverJobSource(new JsonMapper(), uri -> "[{\"id\":\"1\",\"text\":\"Intern\",\"hostedUrl\":\"https://jobs.lever.co/getwingapp/1\",\"descriptionPlain\":\"Main\",\"additionalPlain\":\"Must be a student\"}]");
        assertThat(source.completeSnapshot()).isFalse();
        assertThat(source.fetchChanges(null).jobs().getFirst().requirements()).contains("Main", "Must be a student");
    }
    @Test void locationAloneDoesNotQualifyAsJobContent() {
        var source = new LeverJobSource(new JsonMapper(), uri -> "[{\"id\":\"1\",\"text\":\"Intern\",\"hostedUrl\":\"https://jobs.lever.co/getwingapp/1\",\"categories\":{\"location\":\"Shanghai\"}}]");
        assertThatThrownBy(() -> source.fetchChanges(null)).isInstanceOf(IllegalStateException.class);
    }
}
