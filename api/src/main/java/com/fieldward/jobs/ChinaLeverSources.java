package com.fieldward.jobs;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

@Configuration
@ConditionalOnProperty(name = "fieldward.jobs.lever-china-enabled", havingValue = "true", matchIfMissing = true)
class ChinaLeverSources {
    private final LeverJobSource.Transport transport;

    ChinaLeverSources(@Value("${fieldward.jobs.lever-http-proxy:}") String proxy) {
        transport = LeverJobSource.publicTransport(proxy);
    }

    @Bean JobSource weRideJobSource(JsonMapper json) { return new LeverJobSource(json, transport, "weride"); }
    @Bean JobSource veevaJobSource(JsonMapper json) { return new LeverJobSource(json, transport, "veeva"); }
}
