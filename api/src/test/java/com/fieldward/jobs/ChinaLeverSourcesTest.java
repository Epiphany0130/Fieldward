package com.fieldward.jobs;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;

class ChinaLeverSourcesTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
        .withUserConfiguration(ChinaLeverSources.class)
        .withBean(JsonMapper.class, JsonMapper::new);

    @Test void enabledByDefault() {
        runner.run(context -> assertThat(context.getBeansOfType(JobSource.class)).hasSize(2));
    }
    @Test void rejectsProxyWithCredentialsBeforeFetching() {
        runner.withPropertyValues("fieldward.jobs.lever-http-proxy=http://fixture:secret@127.0.0.1:80")
                .run(context -> assertThat(context.getStartupFailure()).isNotNull());
    }

    @Test void publicTransportRejectsOtherTargetsBeforeConnecting() {
        var transport = LeverJobSource.publicTransport("http://127.0.0.1:1");
        for (String uri : java.util.List.of("http://api.lever.co/v0/postings/veeva",
                "https://another.example/v0/postings/veeva", "https://api.lever.co/private")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> transport.get(java.net.URI.create(uri)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void configuredProxyReceivesOnlyThePublicLeverTunnel() throws Exception {
        var originalSelector = java.net.ProxySelector.getDefault();
        try (var proxy = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"));
             var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            proxy.setSoTimeout(3000);
            var headers = executor.submit(() -> {
                try (var socket = proxy.accept()) {
                    socket.setSoTimeout(3000);
                    var reader = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(),
                            java.nio.charset.StandardCharsets.US_ASCII));
                    var lines = new java.util.ArrayList<String>();
                    for (String line; (line = reader.readLine()) != null && !line.isEmpty();) lines.add(line);
                    socket.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n"
                            .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    return String.join("\n", lines);
                }
            });
            runner.withPropertyValues("fieldward.jobs.lever-http-proxy=http://127.0.0.1:" + proxy.getLocalPort())
                    .run(context -> org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> context.getBean("veevaJobSource", JobSource.class).fetchChanges(null))
                            .isInstanceOf(IllegalStateException.class));
            assertThat(headers.get(4, java.util.concurrent.TimeUnit.SECONDS))
                    .startsWith("CONNECT api.lever.co:443 HTTP/1.1").doesNotContainIgnoringCase("authorization:", "cookie:");
            assertThat(java.net.ProxySelector.getDefault()).isSameAs(originalSelector);
        }
    }

    @Test void canDisableBoth() {
        runner.withPropertyValues("fieldward.jobs.lever-china-enabled=false")
            .run(context -> assertThat(context.getBeansOfType(JobSource.class)).isEmpty());
    }
}
