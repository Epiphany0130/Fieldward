package com.fieldward.jobs;

import java.net.URI;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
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
    private static final Duration PAGE_DEADLINE = Duration.ofSeconds(35);
    private static final int PAGE_SIZE = 100, MAX_PAGES = 11, MAX_BYTES = 2_000_000;
    interface Transport { String get(URI uri) throws Exception; }
    private final JsonMapper json;
    private final Transport transport;
    private final String board;

    @org.springframework.beans.factory.annotation.Autowired
    LeverJobSource(JsonMapper json, @org.springframework.beans.factory.annotation.Value("${fieldward.jobs.lever-http-proxy:}") String proxy) {
        this(json, publicTransport(proxy));
    }
    LeverJobSource(JsonMapper json, Transport transport) { this(json, transport, "getwingapp"); }
    LeverJobSource(JsonMapper json, Transport transport, String board) {
        if (!Set.of("getwingapp", "weride", "veeva").contains(board)) throw new IllegalArgumentException("Unknown board");
        this.json = json; this.transport = transport; this.board = board;
    }
    public String id() { return "lever-" + board; }
    public boolean authorized() { return true; }
    public boolean tracksMissingForVerification() { return true; }
    public boolean completeSnapshot() { return false; }
    public Set<String> allowedHosts() { return Set.of("jobs.lever.co"); }

    public SourceBatch fetchChanges(String cursor) {
        var jobs = new LinkedHashMap<String,SourceJob>();
        try {
            for (int page = 0; page < MAX_PAGES; page++) {
                var uri = URI.create("https://api.lever.co/v0/postings/" + board + "?mode=json&skip=" + page * PAGE_SIZE + "&limit=" + PAGE_SIZE);
                JsonNode data = json.readTree(transport.get(uri));
                if (data == null || !data.isArray() || data.size() > PAGE_SIZE) throw new IllegalStateException("Invalid Lever response");
                for (var item : data) {
                    String title = required(item, "text");
                    var categories = item.path("categories");
                    if (!eligible(title, categories)) continue;
                    String id = required(item, "id"), description = item.path("descriptionPlain").asText(""), url = required(item, "hostedUrl");
                    URI link = URI.create(url);
                    if (!"https".equals(link.getScheme()) || !"jobs.lever.co".equals(link.getHost()) || link.getUserInfo() != null
                            || !link.getPath().equals("/" + board + "/" + id)) throw new IllegalStateException("Invalid Lever posting URL");
                    String location = categories.path("location").asText("");
                    StringBuilder raw = new StringBuilder();
                    if (!location.isBlank()) raw.append("Location: ").append(location.replace("\n", " ")).append("\n");
                    for (String field : new String[]{"team", "department", "commitment"}) {
                        String value = categories.path(field).asText("");
                        if (!value.isBlank()) raw.append(field).append(": ").append(value).append("\n");
                    }
                    for (var otherLocation : categories.path("allLocations")) {
                        if (otherLocation.isString() && !otherLocation.asText().isBlank() && !otherLocation.asText().equals(location))
                            raw.append("Location: ").append(otherLocation.asText()).append("\n");
                    }
                    for (String field : new String[]{"country", "workplaceType"}) {
                        String value = item.path(field).asText("");
                        if (!value.isBlank()) raw.append(field).append(": ").append(value).append("\n");
                    }
                    var salary = item.path("salaryRange");
                    String min = salary.path("min").asText(""), max = salary.path("max").asText("");
                    if (!min.isBlank() || !max.isBlank()) {
                        String currency = salary.path("currency").asText(""), interval = salary.path("interval").asText("");
                        raw.append("Compensation: ").append((currency + " " + min + (!min.isBlank() && !max.isBlank() ? " - " : "") + max + " " + interval).trim()).append("\n");
                    }
                    String salaryDescription = item.path("salaryDescriptionPlain").asText("");
                    if (!salaryDescription.isBlank()) raw.append("Compensation: ").append(salaryDescription.replace("\n", " ")).append("\n");
                    raw.append("\n").append(description);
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
                    var job = new SourceJob(id,title,raw.toString(),url);
                    var previous = jobs.putIfAbsent(id,job);
                    if (previous != null && !previous.equals(job))
                        throw new IllegalStateException("Conflicting Lever posting across pages");
                }
                if (data.size() < PAGE_SIZE) return new SourceBatch(null, List.copyOf(jobs.values()), false);
            }
            throw new IllegalStateException("Lever board exceeds page limit");
        } catch (Exception e) { throw new IllegalStateException("Lever board fetch failed", e); }
    }
    private boolean eligible(String title, JsonNode categories) {
        String name = title.toLowerCase(Locale.ROOT);
        if (board.equals("getwingapp")) return name.matches(".*\\b(intern|internship|graduate|campus)\\b.*");
        String category = (categories.path("team").asText("") + " " + categories.path("commitment").asText("")).toLowerCase(Locale.ROOT);
        boolean earlyCareer = (name + " " + category).matches(".*(\\b(intern|internship|graduate|graduates|grads|campus)\\b|实习|校招|应届|毕业生|generation veeva|entry.level).*");
        boolean technical = (name + " " + category).matches(".*(software|engineer|technical|technology|implementation consultant|developer|algorithm|data|machine learning|artificial intelligence|\\bai\\b|软件|开发|算法|工程师|技术|数据|人工智能|机器学习|研发|测试|运维|前端|后端|计算机).*");
        return earlyCareer && technical;
    }
    private static String required(JsonNode node, String key) {
        var value = node.path(key);
        if (!value.isString() || value.asText().isBlank()) throw new IllegalStateException("Missing Lever " + key);
        return value.asText();
    }
    static Transport publicTransport(String proxy) {
        var builder = newClient();
        if (proxy != null && !proxy.isBlank()) {
            URI endpoint;
            try { endpoint = URI.create(proxy.strip()); }
            catch (IllegalArgumentException invalid) { throw invalidProxy(); }
            if (!"http".equalsIgnoreCase(endpoint.getScheme()) || endpoint.getHost() == null
                    || endpoint.getUserInfo() != null || endpoint.getQuery() != null || endpoint.getFragment() != null
                    || !(endpoint.getPath().isEmpty() || endpoint.getPath().equals("/"))
                    || endpoint.getPort() == 0 || endpoint.getPort() > 65535)
                throw invalidProxy();
            int port = endpoint.getPort() < 0 ? 80 : endpoint.getPort();
            builder.proxy(ProxySelector.of(InetSocketAddress.createUnresolved(endpoint.getHost(), port)));
        }
        var client = builder.build();
        return uri -> {
            if (!"https".equals(uri.getScheme()) || !"api.lever.co".equals(uri.getRawAuthority())
                    || !uri.getPath().startsWith("/v0/postings/"))
                throw new IllegalArgumentException("Expected a public Lever postings URL");
            return get(client, uri, PAGE_DEADLINE, new java.util.concurrent.CountDownLatch(1));
        };
    }

    private static IllegalArgumentException invalidProxy() {
        return new IllegalArgumentException("Lever proxy must be an HTTP proxy address without credentials, query or path");
    }

    private static HttpClient.Builder newClient() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER);
    }
    static String get(URI uri) throws Exception { return get(uri, PAGE_DEADLINE); }
    static String get(URI uri, Duration deadline) throws Exception { return get(uri, deadline, new java.util.concurrent.CountDownLatch(1)); }
    static String get(URI uri, Duration deadline, java.util.concurrent.CountDownLatch workerDone) throws Exception {
        try (var client = newClient().build()) {
            return get(client, uri, deadline, workerDone);
        }
    }

    private static String get(HttpClient client, URI uri, Duration deadline, java.util.concurrent.CountDownLatch workerDone) throws Exception {
        var request = HttpRequest.newBuilder(uri).timeout(PAGE_DEADLINE)
                .header("Accept", "application/json").header("Accept-Encoding", "gzip").GET().build();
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
                byte[] bytes = boundedPage(body);
                String encoding = response.headers().firstValue("Content-Encoding").orElse("identity");
                if ("gzip".equalsIgnoreCase(encoding)) {
                    try (var decoded = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(bytes))) {
                        bytes = boundedPage(decoded);
                    }
                } else if (!"identity".equalsIgnoreCase(encoding)) {
                    throw new IllegalStateException("Unsupported Lever response encoding");
                }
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
    private static byte[] boundedPage(java.io.InputStream stream) throws java.io.IOException {
        byte[] bytes = stream.readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) throw new IllegalStateException("Lever response too large");
        return bytes;
    }

}
