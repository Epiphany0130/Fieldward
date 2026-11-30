package com.fieldward.mentor;

import java.util.UUID;
import java.math.BigDecimal;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/** Provider-reported counts only. Unknown does not mean zero and has no implied price. */
@Component
class ProviderUsage {
    private final JdbcTemplate db;
    private final String endpoint;
    private final BigDecimal cachedRate, uncachedRate, outputRate;
    ProviderUsage(JdbcTemplate db,
            @Value("${fieldward.mentor.endpoint}") String endpoint,
            @Value("${fieldward.mentor.estimate.cached-rate:0.025}") BigDecimal cachedRate,
            @Value("${fieldward.mentor.estimate.uncached-rate:3}") BigDecimal uncachedRate,
            @Value("${fieldward.mentor.estimate.output-rate:6}") BigDecimal outputRate) {
        if (cachedRate.signum() < 0 || uncachedRate.signum() < 0 || outputRate.signum() < 0) throw new IllegalArgumentException("Rates must be nonnegative");
        this.db = db; this.endpoint = endpoint; this.cachedRate = cachedRate; this.uncachedRate = uncachedRate; this.outputRate = outputRate;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public UUID start(String model, boolean streaming) {
        return start(model, streaming, null);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public UUID start(String model, boolean streaming, MentorModel.UsageContext context) {
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO ai_provider_calls(id, model, streaming, account_id, operation, request_id, reservation_id) VALUES (?, ?, ?, ?, ?, ?, ?)",
                id, model, streaming, context == null ? null : context.accountId(), context == null ? null : context.operation(),
                context == null ? null : context.requestId(), context == null ? null : context.reservationId());
        return id;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void observe(UUID id, JsonNode response) {
        var usage = response.path("usage");
        var prompt = usage.path("prompt_tokens");
        var completion = usage.path("completion_tokens");
        var total = usage.path("total_tokens");
        if (!prompt.isIntegralNumber() || !completion.isIntegralNumber() || !total.isIntegralNumber()
                || !prompt.canConvertToLong() || !completion.canConvertToLong() || !total.canConvertToLong()) return;
        long p = prompt.asLong(-1), c = completion.asLong(-1), t = total.asLong(-1);
        if (p < 0 || c < 0 || t < 0 || p > Long.MAX_VALUE - c || p + c != t) return;
        var cache = usage.path("prompt_tokens_details").path("cached_tokens");
        Long cached = cache.isIntegralNumber() && cache.canConvertToLong() && cache.asLong() >= 0 && cache.asLong() <= p ? cache.asLong() : null;
        boolean eligible = cached != null && endpoint.equals("https://api.xiaomimimo.com/v1/chat/completions");
        BigDecimal estimate = eligible ? cachedRate.multiply(BigDecimal.valueOf(cached))
                .add(uncachedRate.multiply(BigDecimal.valueOf(p - cached)))
                .add(outputRate.multiply(BigDecimal.valueOf(c))).movePointLeft(6) : null;
        db.update("UPDATE ai_provider_calls SET usage_status='KNOWN', prompt_tokens=?, completion_tokens=?, total_tokens=?, cached_prompt_tokens=?, estimated_standard_cost=CASE WHEN model='mimo-v2.6-pro' AND ? THEN CAST(? AS numeric) END, estimate_currency=CASE WHEN model='mimo-v2.6-pro' AND ? THEN 'CNY' END, estimate_cached_rate=CASE WHEN model='mimo-v2.6-pro' AND ? THEN CAST(? AS numeric) END, estimate_uncached_rate=CASE WHEN model='mimo-v2.6-pro' AND ? THEN CAST(? AS numeric) END, estimate_output_rate=CASE WHEN model='mimo-v2.6-pro' AND ? THEN CAST(? AS numeric) END, usage_recorded_at=now() WHERE id=? AND usage_status='UNKNOWN'", p, c, t, cached, eligible, estimate, eligible, eligible, cachedRate, eligible, uncachedRate, eligible, outputRate, id);
    }
}
