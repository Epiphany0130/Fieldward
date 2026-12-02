package com.fieldward.jobs;

import com.fieldward.FieldwardApplication;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.annotation.DirtiesContext;

/** Global analysis quotas and scan cursors belong to the database serving this test context. */
@SpringBootTest(classes = {FieldwardApplication.class, JobAnalysisIntegrationTest.Database.class}, properties = {
        "fieldward.admin.email=", "fieldward.admin.password=", "fieldward.mentor.api-key=",
        "fieldward.jobs.sync-initial-delay-ms=86400000"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
abstract class JobAnalysisIntegrationTest {
    @TestConfiguration(proxyBeanMethods = false)
    static class Database {
        @Bean(destroyMethod = "close")
        EmbeddedPostgres jobTestPostgres() throws IOException {
            return EmbeddedPostgres.start();
        }

        @Bean
        DataSource dataSource(EmbeddedPostgres jobTestPostgres) {
            var data = jobTestPostgres.getPostgresDatabase();
            // Embedded PostgreSQL omits pgvector, installed only by migration V1.
            Flyway.configure().dataSource(data).baselineVersion("1").load().baseline();
            return data;
        }
    }
}
