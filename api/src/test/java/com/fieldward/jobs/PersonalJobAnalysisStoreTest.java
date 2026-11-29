package com.fieldward.jobs;

import com.fieldward.PostgresIntegrationTest;
import com.fieldward.credits.CreditService;
import com.fieldward.mentor.MentorModel;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PersonalJobAnalysisStoreTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate db; @Autowired CreditService credits; @Autowired TransactionTemplate tx; @Autowired JsonMapper json;
    @Test void featureIsHardDisabledEvenWithBudgetAndExistingResult() {
        long account=db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES ('analysis-disabled@test','x','x','STUDENT') RETURNING id",Long.class);
        db.update("INSERT INTO job_sources(id,name,authorized) VALUES ('analysis-disabled','test',true)");
        long job=db.queryForObject("INSERT INTO jobs(source_id,source_job_id) VALUES ('analysis-disabled','one') RETURNING id",Long.class);
        long version=db.queryForObject("INSERT INTO job_versions(job_id,title,requirements,source_url) VALUES (?,'job','SQL','https://example.com/job') RETURNING id",Long.class,job);
        db.update("INSERT INTO personal_job_analyses(account_id,job_version_id,evidence_version,status,result) VALUES (?,?,'old','READY',CAST(? AS jsonb))",account,version,"{\"percent\":100,\"findings\":[]}");
        var model=mock(MentorModel.class);
        var service=new PersonalJobAnalysisService(db,json,model,credits,tx,List.of(),100);
        assertThatThrownBy(() -> service.analyze(account,version)).hasMessageContaining("暂未开放");
        assertThatThrownBy(() -> service.evidence(account,1)).hasMessageContaining("暂未开放");
        verifyNoInteractions(model);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_reservations WHERE account_id=?",Integer.class,account)).isZero();
    }
}
