package com.fieldward.mentor;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/** Provider-reported counts only. Unknown does not mean zero and has no implied price. */
@Component
class ProviderUsage {
    private final JdbcTemplate db;
    ProviderUsage(JdbcTemplate db) { this.db = db; }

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
        if (!prompt.isIntegralNumber() || !completion.isIntegralNumber() || !total.isIntegralNumber()) return;
        long p = prompt.asLong(-1), c = completion.asLong(-1), t = total.asLong(-1);
        if (p < 0 || c < 0 || t < 0) return;
        db.update("UPDATE ai_provider_calls SET usage_status='KNOWN', prompt_tokens=?, completion_tokens=?, total_tokens=?, usage_recorded_at=now() WHERE id=? AND usage_status='UNKNOWN'", p, c, t, id);
    }
}
