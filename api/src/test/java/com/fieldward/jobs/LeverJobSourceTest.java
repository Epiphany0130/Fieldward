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
    @Test void chinaCampusBoardIncludesRelevantOpeningsAndKeepsSourceDetails() {
        var source = new LeverJobSource(new JsonMapper(), uri -> """
            [{"id":"1","text":"New Grads 2026 - General Software Engineer","hostedUrl":"https://jobs.lever.co/weride/1","descriptionPlain":"Build systems","categories":{"location":"China","team":"Campus Recruiting","commitment":"Full-time"}},
             {"id":"2","text":"Marketing Intern","hostedUrl":"https://jobs.lever.co/weride/2","descriptionPlain":"Marketing","categories":{"location":"Singapore"}},
             {"id":"3","text":"Software Engineer","hostedUrl":"https://jobs.lever.co/weride/3","descriptionPlain":"Build systems","categories":{"location":"China"}}]
            """, "weride");
        var batch = source.fetchChanges(null);
        assertThat(source.id()).isEqualTo("lever-weride");
        assertThat(batch.jobs()).extracting(JobSource.SourceJob::sourceJobId).containsExactly("1");
        assertThat(batch.jobs().getFirst().requirements()).contains("China", "Campus Recruiting", "Full-time");
    }
    @Test void chineseTechnicalCampusRolesAndAllSourceLocationsAreRetained() {
        var source = new LeverJobSource(new JsonMapper(), uri -> """
            [{"id":"1","text":"软件开发实习生","hostedUrl":"https://jobs.lever.co/weride/1","descriptionPlain":"开发","categories":{"location":"杭州","allLocations":["杭州","苏州"]}},
             {"id":"2","text":"算法工程师（校招）","hostedUrl":"https://jobs.lever.co/weride/2","descriptionPlain":"算法","categories":{"location":"成都"}},
             {"id":"3","text":"Software Engineer Intern","hostedUrl":"https://jobs.lever.co/weride/3","descriptionPlain":"Build","categories":{"location":"Unknown"}}]
            """, "weride");
        var jobs = source.fetchChanges(null).jobs();
        assertThat(jobs).extracting(JobSource.SourceJob::sourceJobId).containsExactly("1", "2", "3");
        assertThat(jobs.getFirst().requirements()).contains("杭州", "苏州");
        assertThat(jobs.get(2).requirements()).contains("Unknown");
    }
    @Test void preservesSalaryRangeAndGenerationVeevaTechnicalConsulting() {
        var source = new LeverJobSource(new JsonMapper(), uri -> """
            [{"id":"a","text":"Associate Consultant - Entry-Level Technology Consulting","descriptionPlain":"Technology consulting","hostedUrl":"https://jobs.lever.co/veeva/a","categories":{"team":"Generation Veeva - APAC","location":"China - Shanghai"},"salaryRange":{"min":100,"max":200,"currency":"CNY","interval":"month"},"salaryDescriptionPlain":"Before tax"}]
            """, "veeva");
        assertThat(source.fetchChanges(null).jobs().getFirst().requirements()).contains("Compensation: CNY 100 - 200 month", "Before tax");
    }
    @Test void includesVeevaImplementationConsultantIntern() {
        var source = new LeverJobSource(new JsonMapper(), uri -> """
            [{"id":"bd55ddbb-577f-4961-aeeb-c3736af0b110","text":"Implementation Consultant Intern","descriptionPlain":"Implement software applications","hostedUrl":"https://jobs.lever.co/veeva/bd55ddbb-577f-4961-aeeb-c3736af0b110","categories":{"location":"China - Shanghai","team":"Generation Veeva - APAC","department":"Generation Veeva","commitment":"Internship"}}]
            """, "veeva");
        assertThat(source.fetchChanges(null).jobs()).hasSize(1);
    }
    @Test void veevaShanghaiTechnicalInternIsIncluded() {
        var urls = new ArrayList<String>();
        var source = new LeverJobSource(new JsonMapper(), uri -> {
            urls.add(uri.toString());
            return """
              [{"id":"a","text":"Intern Technical Consultant","descriptionPlain":"Learn implementation","hostedUrl":"https://jobs.lever.co/veeva/a","categories":{"location":"China - Shanghai"}}]
              """;
        }, "veeva");
        assertThat(source.fetchChanges(null).jobs()).hasSize(1);
        assertThat(urls).containsExactly("https://api.lever.co/v0/postings/veeva?mode=json&skip=0&limit=100");
    }
    @Test void malformedOrUntrustedResponseFailsTheWholeBatch() {
        var source = new LeverJobSource(new JsonMapper(), uri -> "[{\"id\":\"1\",\"text\":\"Intern\",\"descriptionPlain\":\"work\",\"hostedUrl\":\"https://evil.example/1\"}]");
        assertThatThrownBy(() -> source.fetchChanges(null)).isInstanceOf(IllegalStateException.class);
        var malformed = new LeverJobSource(new JsonMapper(), uri -> "{}");
        assertThatThrownBy(() -> malformed.fetchChanges(null)).isInstanceOf(IllegalStateException.class);
    }
    @Test void overlappingPagesCountOnePostingAndRejectAnInconsistentFetch() {
        String posting = """
                {"id":"1","text":"Software Intern","descriptionPlain":"SQL","hostedUrl":"https://jobs.lever.co/getwingapp/1"}
                """.strip();
        String full = "[" + posting + ",{\"text\":\"Senior Engineer\"}".repeat(99) + "]";
        var second = new java.util.concurrent.atomic.AtomicReference<>(posting);
        var source = new LeverJobSource(new JsonMapper(), uri -> uri.getQuery().contains("skip=0&") ? full : "[" + second.get() + "]");
        assertThat(source.fetchChanges(null).jobs()).extracting(JobSource.SourceJob::sourceJobId).containsExactly("1");
        second.set(posting.replace("SQL","Python"));
        assertThatThrownBy(() -> source.fetchChanges(null)).isInstanceOf(IllegalStateException.class);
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
    @Test void negotiatesGzipAndAppliesThePageLimitToDecodedBytes() throws Exception {
        var accepted = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            accepted.set(exchange.getRequestHeaders().getFirst("Accept-Encoding"));
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            exchange.sendResponseHeaders(200, 0);
            try (var compressed = new java.util.zip.GZIPOutputStream(exchange.getResponseBody())) {
                if (exchange.getRequestURI().getPath().equals("/large")) compressed.write(new byte[2_000_001]);
                else compressed.write("[]".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        });
        server.start();
        try {
            var base = java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            assertThat(LeverJobSource.get(base.resolve("/small"))).isEqualTo("[]");
            assertThat(accepted.get()).isEqualTo("gzip");
            assertThatThrownBy(() -> LeverJobSource.get(base.resolve("/large")))
                    .hasRootCauseMessage("Lever response too large");
        } finally { server.stop(0); }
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
        var batch = source.fetchChanges(null);
        assertThat(batch.completeSnapshot()).isFalse();
        assertThat(batch.jobs().getFirst().requirements()).contains("Main", "Must be a student");
    }
    @Test void locationAloneDoesNotQualifyAsJobContent() {
        var source = new LeverJobSource(new JsonMapper(), uri -> "[{\"id\":\"1\",\"text\":\"Intern\",\"hostedUrl\":\"https://jobs.lever.co/getwingapp/1\",\"categories\":{\"location\":\"Shanghai\"}}]");
        assertThatThrownBy(() -> source.fetchChanges(null)).isInstanceOf(IllegalStateException.class);
    }
}
