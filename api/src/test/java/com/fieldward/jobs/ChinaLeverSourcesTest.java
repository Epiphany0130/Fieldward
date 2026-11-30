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
    @Test void canDisableBoth() {
        runner.withPropertyValues("fieldward.jobs.lever-china-enabled=false")
            .run(context -> assertThat(context.getBeansOfType(JobSource.class)).isEmpty());
    }
}
