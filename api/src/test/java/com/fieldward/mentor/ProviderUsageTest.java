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

    @Test void rejectsPartialEstimateSnapshots() {
        UUID id = usage.start("mimo-v2.6-pro", false);
        usage.observe(id, json.readTree("{\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":4,\"total_tokens\":14,\"prompt_tokens_details\":{\"cached_tokens\":0}}}"));
        assertThatThrownBy(() -> db.update("UPDATE ai_provider_calls SET estimate_cached_rate=NULL WHERE id=?", id))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    @Test void rejectsOverflowAndInconsistentTokenCounts() {
        for (String fields : java.util.List.of(
                "\"prompt_tokens\":18446744073709551616,\"completion_tokens\":1,\"total_tokens\":1",
                "\"prompt_tokens\":1,\"completion_tokens\":18446744073709551616,\"total_tokens\":1",
                "\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":18446744073709551616",
                "\"prompt_tokens\":10,\"completion_tokens\":4,\"total_tokens\":13",
                "\"prompt_tokens\":9223372036854775807,\"completion_tokens\":1,\"total_tokens\":0")) {
            UUID invalid = usage.start("mimo-v2.6-pro", false);
            usage.observe(invalid, json.readTree("{\"usage\":{" + fields + "}}"));
            assertThat(db.queryForObject("SELECT usage_status FROM ai_provider_calls WHERE id=?", String.class, invalid)).isEqualTo("UNKNOWN");
        }
    }

    @Test void estimatesOnlyWhenCacheAndMatchingRateAreKnown() {
        UUID known = usage.start("mimo-v2.6-pro", false);
        usage.observe(known, json.readTree("{\"usage\":{\"prompt_tokens\":1000000,\"completion_tokens\":1000000,\"total_tokens\":2000000,\"prompt_tokens_details\":{\"cached_tokens\":500000}}}"));
        var row = db.queryForMap("SELECT cached_prompt_tokens, estimated_standard_cost, estimate_currency FROM ai_provider_calls WHERE id=?", known);
        assertThat(row.get("cached_prompt_tokens")).isEqualTo(500000L);
        assertThat((java.math.BigDecimal) row.get("estimated_standard_cost")).isEqualByComparingTo("7.5125");
        assertThat(row.get("estimate_currency")).isEqualTo("CNY");

        UUID absent = usage.start("mimo-v2.6-pro", false);
        usage.observe(absent, json.readTree("{\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":4,\"total_tokens\":14}}"));
        assertThat(db.queryForMap("SELECT cached_prompt_tokens, estimated_standard_cost FROM ai_provider_calls WHERE id=?", absent).values()).containsOnlyNulls();
        UUID invalid = usage.start("mimo-v2.6-pro", false);
        usage.observe(invalid, json.readTree("{\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":4,\"total_tokens\":14,\"prompt_tokens_details\":{\"cached_tokens\":11}}}"));
        assertThat(db.queryForMap("SELECT cached_prompt_tokens, estimated_standard_cost FROM ai_provider_calls WHERE id=?", invalid).values()).containsOnlyNulls();
        UUID other = usage.start("other-model", false);
        usage.observe(other, json.readTree("{\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":4,\"total_tokens\":14,\"prompt_tokens_details\":{\"cached_tokens\":0}}}"));
        assertThat(db.queryForObject("SELECT estimated_standard_cost FROM ai_provider_calls WHERE id=?", java.math.BigDecimal.class, other)).isNull();
    }

    @Test void storesExplicitAttributionAndKeepsLegacyCallsUnattributed() {
        long account = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?, 'test', 'fixture', 'STUDENT') RETURNING id", Long.class, UUID.randomUUID() + "@test.invalid");
        db.update("INSERT INTO credit_reservations(request_id,account_id,stage,max_points,status) VALUES ('reservation-1', ?, 'FREE', 1, 'ACTIVE')", account);
        var context = new MentorModel.UsageContext(account, "job_analysis", "request-1", "reservation-1");
        UUID attributed = usage.start("test", false, context);
        var row = db.queryForMap("SELECT account_id, operation, request_id, reservation_id FROM ai_provider_calls WHERE id=?", attributed);
        assertThat(row).containsEntry("account_id", account).containsEntry("operation", "job_analysis")
                .containsEntry("request_id", "request-1").containsEntry("reservation_id", "reservation-1");
        assertThatThrownBy(() -> usage.start("test", false, new MentorModel.UsageContext(account, "bad", null, "missing")))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        long other = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?, 'test', 'fixture', 'STUDENT') RETURNING id", Long.class, UUID.randomUUID() + "@test.invalid");
        assertThatThrownBy(() -> usage.start("test", false, new MentorModel.UsageContext(other, "bad", null, "reservation-1")))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        db.update("DELETE FROM accounts WHERE id=?", account);
        assertThat(db.queryForObject("SELECT count(*) FROM ai_provider_calls WHERE id=?", Integer.class, attributed)).isZero();
        UUID legacy = usage.start("test", false);
        assertThat(db.queryForMap("SELECT account_id, operation, request_id, reservation_id FROM ai_provider_calls WHERE id=?", legacy).values())
                .containsOnlyNulls();
    }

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
            assertThatThrownBy(() -> model.completeJson("test", java.util.Map.of(), 10, java.time.Duration.ofSeconds(5), new MentorModel.UsageContext(null, "invalid_response", "req", null)))
                    .isInstanceOf(java.io.IOException.class);
            assertThat(db.queryForObject("SELECT total_tokens FROM ai_provider_calls WHERE model='invalid-output-test'", Long.class)).isEqualTo(9L);
            assertThat(db.queryForObject("SELECT operation FROM ai_provider_calls WHERE model='invalid-output-test'", String.class)).isEqualTo("invalid_response");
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
