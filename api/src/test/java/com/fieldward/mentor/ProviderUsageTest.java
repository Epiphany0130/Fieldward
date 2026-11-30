package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

class ProviderUsageTest extends PostgresIntegrationTest {
    @Autowired ProviderUsage usage;
    @Autowired JdbcTemplate db;
    private final JsonMapper json = JsonMapper.builder().build();

    @Test void recordsKnownUsageOnceAndKeepsUnknownWhenAbsent() {
        UUID known = usage.start("test-model", false);
        usage.observe(known, json.readTree("{\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":4,\"total_tokens\":14}}"));
        usage.observe(known, json.readTree("{\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":4,\"total_tokens\":14}}"));
        assertThat(db.queryForObject("SELECT total_tokens FROM ai_provider_calls WHERE id=?", Long.class, known)).isEqualTo(14L);
        assertThat(db.queryForObject("SELECT count(*) FROM ai_provider_calls WHERE id=?", Integer.class, known)).isEqualTo(1);
        UUID unknown = usage.start("test-model", true);
        usage.observe(unknown, json.readTree("{\"usage\":null}"));
        assertThat(db.queryForObject("SELECT usage_status FROM ai_provider_calls WHERE id=?", String.class, unknown)).isEqualTo("UNKNOWN");
    }
    @Test void recordsUsageBeforeRejectingInvalidModelContent() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":2,\"total_tokens\":9},\"choices\":[{\"message\":{\"content\":\"bad json\"}}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        var model = new MentorModel(json, "http://127.0.0.1:" + server.getAddress().getPort(), "fixture", "invalid-output-test", usage);
        try {
            assertThatThrownBy(() -> model.completeJson("test", java.util.Map.of(), 10, java.time.Duration.ofSeconds(5)))
                    .isInstanceOf(java.io.IOException.class);
            assertThat(db.queryForObject("SELECT total_tokens FROM ai_provider_calls WHERE model='invalid-output-test'", Long.class)).isEqualTo(9L);
        } finally { model.destroy(); server.stop(0); }
    }

    @Test void streamRecordsReportedUsageEvenWhenItEndsWithoutCompletion() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "data: {\"usage\":{\"prompt_tokens\":4,\"completion_tokens\":1,\"total_tokens\":5},\"choices\":[]}\n\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        var model = new MentorModel(json, "http://127.0.0.1:" + server.getAddress().getPort(), "fixture", "truncated-stream-test", usage);
        try {
            assertThatThrownBy(() -> model.stream(java.util.List.of(), text -> {})).isInstanceOf(java.io.IOException.class);
            assertThat(db.queryForObject("SELECT total_tokens FROM ai_provider_calls WHERE model='truncated-stream-test'", Long.class)).isEqualTo(5L);
        } finally { model.destroy(); server.stop(0); }
    }

    @Test void observationFailureDoesNotDiscardSuccessfulOutput() throws Exception {
        var recorder = org.mockito.Mockito.mock(ProviderUsage.class);
        org.mockito.Mockito.when(recorder.start(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(UUID.randomUUID());
        org.mockito.Mockito.doThrow(new org.springframework.dao.DataAccessResourceFailureException("database unavailable"))
                .when(recorder).observe(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String request = new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String data = request.contains("\"stream\":true")
                ? "data: {\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2},\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                : "{\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2},\"choices\":[{\"message\":{\"content\":\"{\\\"ok\\\":true}\"}}]}";
            byte[] body = data.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        var model = new MentorModel(json, "http://127.0.0.1:" + server.getAddress().getPort(), "fixture", "fixture", recorder);
        try {
            assertThat(model.completeJson("test", java.util.Map.of(), 10, java.time.Duration.ofSeconds(5)).path("ok").asBoolean()).isTrue();
            var reply = new StringBuilder();
            model.stream(java.util.List.of(), reply::append);
            assertThat(reply.toString()).isEqualTo("ok");
        } finally { model.destroy(); server.stop(0); }
    }

}
