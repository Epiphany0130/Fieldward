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
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO ai_provider_calls(id, model, streaming) VALUES (?, ?, ?)", id, model, streaming);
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
