package com.fieldward.jobs;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class PersonalJobAnalysisWorkerTest {
    @Test void stopsAfterOneCompleteRoundOfAlreadySeenPairs() {
        var cycle=new PersonalJobAnalysisWorker.ScanCycle();
        assertThat(cycle.observe(1,10)).isEqualTo(PersonalJobAnalysisWorker.ScanDecision.PROCESS);
        assertThat(cycle.observe(1,10)).isEqualTo(PersonalJobAnalysisWorker.ScanDecision.STOP);
    }
    @Test void continuesForAccountsWithMoreJobs() {
        var cycle=new PersonalJobAnalysisWorker.ScanCycle();
        assertThat(cycle.observe(1,10)).isEqualTo(PersonalJobAnalysisWorker.ScanDecision.PROCESS);
        assertThat(cycle.observe(2,10)).isEqualTo(PersonalJobAnalysisWorker.ScanDecision.PROCESS);
        assertThat(cycle.observe(1,10)).isEqualTo(PersonalJobAnalysisWorker.ScanDecision.SKIP);
        assertThat(cycle.observe(2,20)).isEqualTo(PersonalJobAnalysisWorker.ScanDecision.PROCESS);
        assertThat(cycle.observe(1,10)).isEqualTo(PersonalJobAnalysisWorker.ScanDecision.SKIP);
        assertThat(cycle.observe(2,10)).isEqualTo(PersonalJobAnalysisWorker.ScanDecision.STOP);
    }
    @Test void disabledWorkerDoesNotAccessDatabaseOrModel() {
        var db=org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var service=org.mockito.Mockito.mock(PersonalJobAnalysisService.class);
        var model=org.mockito.Mockito.mock(com.fieldward.mentor.MentorModel.class);
        var worker=new PersonalJobAnalysisWorker(db,service,model,org.mockito.Mockito.mock(org.springframework.transaction.support.TransactionTemplate.class),false);
        try { worker.process(); org.mockito.Mockito.verifyNoInteractions(db,service,model); } finally { worker.destroy(); }
    }
    @Test void missingModelDoesNotAccessDatabase() {
        var db=org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var service=org.mockito.Mockito.mock(PersonalJobAnalysisService.class);
        var model=org.mockito.Mockito.mock(com.fieldward.mentor.MentorModel.class);
        var worker=new PersonalJobAnalysisWorker(db,service,model,org.mockito.Mockito.mock(org.springframework.transaction.support.TransactionTemplate.class),true);
        try { worker.process(); org.mockito.Mockito.verifyNoInteractions(db,service); } finally { worker.destroy(); }
    }
    @Test void optionsFollowEnabledConfiguration() {
        PersonalJobAnalysisService service=null;
        assertThat(new PersonalJobAnalysisController(service,1,10,true).options().dailyLimit()).isEqualTo(10);
        assertThat(new PersonalJobAnalysisController(service,1,10,true).options().globalDailyLimit()).isEqualTo(100);
        assertThat(new PersonalJobAnalysisController(service,1,10,false).options().dailyLimit()).isZero();
    }

}
