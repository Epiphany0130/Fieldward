package com.fieldward.jobs;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Public employer board; bounded reads never infer that missing postings have closed. */
@Component
@ConditionalOnProperty(name = "fieldward.jobs.lever-wing-enabled", havingValue = "true")
class LeverJobSource implements JobSource {
    private static final int PAGE_SIZE = 100, MAX_PAGES = 11, MAX_BYTES = 2_000_000;
    interface Transport { String get(URI uri) throws Exception; }
    private final JsonMapper json;
    private final Transport transport;

    @org.springframework.beans.factory.annotation.Autowired
    LeverJobSource(JsonMapper json) { this(json, LeverJobSource::get); }
    LeverJobSource(JsonMapper json, Transport transport) { this.json = json; this.transport = transport; }
    public String id() { return "lever-getwingapp"; }
    public boolean authorized() { return true; }
    public boolean tracksMissingForVerification() { return true; }
    public boolean completeSnapshot() { return false; }
    public Set<String> allowedHosts() { return Set.of("jobs.lever.co"); }

    public SourceBatch fetchChanges(String cursor) {
        var jobs = new ArrayList<SourceJob>();
        try {
            for (int page = 0; page < MAX_PAGES; page++) {
                var uri = URI.create("https://api.lever.co/v0/postings/getwingapp?mode=json&skip=" + page * PAGE_SIZE + "&limit=" + PAGE_SIZE);
                JsonNode data = json.readTree(transport.get(uri));
                if (data == null || !data.isArray() || data.size() > PAGE_SIZE) throw new IllegalStateException("Invalid Lever response");
                for (var item : data) {
                    String title = required(item, "text");
                    if (!title.toLowerCase(Locale.ROOT).matches(".*\\b(intern|internship|graduate|campus)\\b.*")) continue;
                    String id = required(item, "id"), description = item.path("descriptionPlain").asText(""), url = required(item, "hostedUrl");
                    URI link = URI.create(url);
                    if (!"https".equals(link.getScheme()) || !"jobs.lever.co".equals(link.getHost()) || link.getUserInfo() != null
                            || !link.getPath().equals("/getwingapp/" + id)) throw new IllegalStateException("Invalid Lever posting URL");
                    var categories = item.path("categories");
                    String location = categories.path("location").asText("");
                    StringBuilder raw = new StringBuilder();
                    if (!location.isBlank()) raw.append("Location: ").append(location).append("\n\n");
                    raw.append(description);
                    String additional = item.path("additionalPlain").asText("");
                    if (!additional.isBlank()) raw.append("\n\n").append(additional);
                    boolean hasContent = !description.isBlank() || !additional.isBlank();
                    for (var list : item.path("lists")) {
                        raw.append("\n\n").append(list.path("text").asText(""));
                        // Lever exposes list content as HTML; preserve it without interpreting it.
                        String content = list.path("content").asText("");
                        raw.append("\n").append(content);
                        if (!content.isBlank()) hasContent = true;
                    }
                    if (!hasContent) throw new IllegalStateException("Empty Lever description");
                    jobs.add(new SourceJob(id, title, raw.toString(), url));
                }
                if (data.size() < PAGE_SIZE) return new SourceBatch(null, jobs, page == 0);
            }
            throw new IllegalStateException("Lever board exceeds page limit");
        } catch (Exception e) { throw new IllegalStateException("Lever board fetch failed", e); }
    }
    private static String required(JsonNode node, String key) {
        var value = node.path(key);
        if (!value.isString() || value.asText().isBlank()) throw new IllegalStateException("Missing Lever " + key);
        return value.asText();
    }
    static String get(URI uri) throws Exception { return get(uri, Duration.ofSeconds(20)); }
    static String get(URI uri, Duration deadline) throws Exception { return get(uri, deadline, new java.util.concurrent.CountDownLatch(1)); }
    static String get(URI uri, Duration deadline, java.util.concurrent.CountDownLatch workerDone) throws Exception {
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).header("Accept", "application/json").GET().build();
        var bodyRef = new java.util.concurrent.atomic.AtomicReference<java.io.InputStream>();
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        var bodyLock = new Object();
        var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        var future = executor.submit(() -> {
            try {
            var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var body = response.body()) {
                synchronized (bodyLock) {
                    if (cancelled.get()) throw new java.util.concurrent.CancellationException();
                    bodyRef.set(body);
                }
                if (response.statusCode() != 200) throw new IllegalStateException("Lever HTTP " + response.statusCode());
                byte[] bytes = body.readNBytes(MAX_BYTES + 1);
                if (bytes.length > MAX_BYTES) throw new IllegalStateException("Lever response too large");
                return new String(bytes, StandardCharsets.UTF_8);
            }
            } finally { workerDone.countDown(); }
        });
        try { return future.get(deadline.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS); }
        finally {
            java.io.InputStream body;
            synchronized (bodyLock) { cancelled.set(true); body = bodyRef.get(); }
            future.cancel(true);
            if (body != null) try { body.close(); } catch (java.io.IOException ignored) { }
            executor.shutdownNow();
        }
    }
}
