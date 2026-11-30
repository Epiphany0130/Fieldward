-- A public-rate benchmark, never an actual bill. Historical calls remain unknown.
ALTER TABLE ai_provider_calls
    ADD COLUMN cached_prompt_tokens bigint,
    ADD COLUMN estimated_standard_cost numeric,
    ADD COLUMN estimate_currency text,
    ADD COLUMN estimate_cached_rate numeric,
    ADD COLUMN estimate_uncached_rate numeric,
    ADD COLUMN estimate_output_rate numeric,
    ADD CONSTRAINT ai_provider_calls_cached_valid CHECK (cached_prompt_tokens IS NULL OR (usage_status = 'KNOWN' AND cached_prompt_tokens >= 0 AND cached_prompt_tokens <= prompt_tokens)),
    ADD CONSTRAINT ai_provider_calls_estimate_complete CHECK (
        (estimated_standard_cost IS NULL AND estimate_currency IS NULL AND estimate_cached_rate IS NULL AND estimate_uncached_rate IS NULL AND estimate_output_rate IS NULL)
        OR (estimated_standard_cost IS NOT NULL AND estimated_standard_cost >= 0 AND estimate_currency IS NOT NULL AND estimate_cached_rate IS NOT NULL AND estimate_cached_rate >= 0 AND estimate_uncached_rate IS NOT NULL AND estimate_uncached_rate >= 0 AND estimate_output_rate IS NOT NULL AND estimate_output_rate >= 0 AND cached_prompt_tokens IS NOT NULL)
    );
