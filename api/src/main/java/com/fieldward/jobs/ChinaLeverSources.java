package com.fieldward.jobs;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

@Configuration
@ConditionalOnProperty(name = "fieldward.jobs.lever-china-enabled", havingValue = "true", matchIfMissing = true)
class ChinaLeverSources {
    @Bean JobSource weRideJobSource(JsonMapper json) { return new LeverJobSource(json, LeverJobSource::get, "weride"); }
    @Bean JobSource veevaJobSource(JsonMapper json) { return new LeverJobSource(json, LeverJobSource::get, "veeva"); }
}
