package com.fieldward.mentor;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

/** Provider-reported counts only. Unknown does not mean zero and has no implied price. */
@Component
class ProviderUsage {
    private final JdbcTemplate db;
    private final String endpoint;
    private final BigDecimal cachedRate, uncachedRate, outputRate;
    private final String configuredModel;
    private final int diagnosisAttempts, interviewAttempts;
    ProviderUsage(JdbcTemplate db,
            @Value("${fieldward.mentor.endpoint}") String endpoint,
            @Value("${fieldward.mentor.model}") String configuredModel,
            @Value("${fieldward.mentor.desktop-diagnosis-attempts-per-day:9}") int diagnosisAttempts,
            @Value("${fieldward.mentor.desktop-interview-attempts-per-day:5}") int interviewAttempts,
            @Value("${fieldward.mentor.estimate.cached-rate:0.025}") BigDecimal cachedRate,
            @Value("${fieldward.mentor.estimate.uncached-rate:3}") BigDecimal uncachedRate,
            @Value("${fieldward.mentor.estimate.output-rate:6}") BigDecimal outputRate) {
        if (cachedRate.signum() < 0 || uncachedRate.signum() < 0 || outputRate.signum() < 0) throw new IllegalArgumentException("Rates must be nonnegative");
        if (diagnosisAttempts < 1 || interviewAttempts < 1) throw new IllegalArgumentException("Desktop call limits must be positive");
        this.configuredModel = configuredModel;
        this.diagnosisAttempts = diagnosisAttempts;
        this.interviewAttempts = interviewAttempts;
        this.db = db; this.endpoint = endpoint; this.cachedRate = cachedRate; this.uncachedRate = uncachedRate; this.outputRate = outputRate;
    }

    private boolean desktop(MentorModel.UsageContext context) {
        return context != null && ("DESKTOP_DIAGNOSIS".equals(context.operation()) || "STUDENT_INTERVIEW".equals(context.operation()));
    }

    // Each business gate commits a unique operation key before a potentially billable call.
    // The derived UUID binds admission and dispatch; older usage records keep their original random IDs.
    private UUID attemptId(MentorModel.UsageContext context) {
        String key = "fieldward:desktop:" + context.accountId() + ":" + context.operation() + ":" + context.requestId();
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
    }

    void checkDesktopCapacity(long account, String operation) {
        int limit = operation.equals("DESKTOP_DIAGNOSIS") ? diagnosisAttempts : interviewAttempts;
        long used = db.queryForObject("""
                SELECT count(*) FROM ai_provider_calls WHERE account_id=? AND operation=?
                      AND operation IN ('DESKTOP_DIAGNOSIS','STUDENT_INTERVIEW')
                      AND created_at > statement_timestamp() - interval '24 hours'
                """, Long.class, account, operation);
        if (used >= limit) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                "当前阶段近 24 小时的模型调用次数已满，请稍后从已有进度继续。本次没有调用模型。");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void admitDesktop(MentorModel.UsageContext context) {
        if (!desktop(context) || context.accountId() == null || context.requestId() == null || context.reservationId() == null)
            throw new IllegalArgumentException("Expected an attributed desktop model attempt");
        db.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", Object.class,
                "fieldward:desktop-limit:" + context.accountId() + ":" + context.operation());
        checkDesktopCapacity(context.accountId(), context.operation());
        int inserted = db.update("""
                INSERT INTO ai_provider_calls(id,model,streaming,account_id,operation,request_id,reservation_id,created_at)
                VALUES (?,?,false,?,?,?,?,clock_timestamp()) ON CONFLICT (id) DO NOTHING
                """, attemptId(context), configuredModel, context.accountId(), context.operation(), context.requestId(), context.reservationId());
        if (inserted != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "本轮请求已登记，请刷新进度。");
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public UUID start(String model, boolean streaming) {
        return start(model, streaming, null);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public UUID start(String model, boolean streaming, MentorModel.UsageContext context) {
        if (desktop(context)) {
            UUID id = attemptId(context);
            int claimed = db.update("""
                    UPDATE ai_provider_calls SET model=?, dispatch_started_at=clock_timestamp()
                    WHERE id=? AND account_id=? AND operation=? AND request_id=? AND reservation_id=?
                      AND dispatch_started_at IS NULL AND usage_status='UNKNOWN'
                    """, model, id, context.accountId(), context.operation(), context.requestId(), context.reservationId());
            if (claimed != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "本轮请求未获额度或已发出，请刷新进度。");
            return id;
        }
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
