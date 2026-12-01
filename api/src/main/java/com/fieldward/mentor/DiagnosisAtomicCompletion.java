package com.fieldward.mentor;

import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.fieldward.realtime.RealtimeSessionService;

/** Commits the session transition, credit settlement and report together. */
@Service
public class DiagnosisAtomicCompletion {
    private final RealtimeSessionService sessions;
    private final DiagnosisReports reports;

    public DiagnosisAtomicCompletion(RealtimeSessionService sessions, DiagnosisReports reports) {
        this.sessions = sessions;
        this.reports = reports;
    }

    @Transactional
    public DiagnosisReports.Report complete(long account, UUID session, String finishRequest,
                                             String reportEvent, long epoch, DiagnosisReports.Input input) {
        sessions.finishDiagnosisAtEpoch(account, session, finishRequest, epoch);
        return reports.completeAtEpoch(account, session, reportEvent, input, epoch);
    }

    @Transactional
    public DiagnosisReports.Report recover(long account, UUID session, UUID operation, String finishRequest,
                                            String reportEvent, long epoch, DiagnosisReports.Input input) {
        sessions.authorizeDiagnosisRecovery(account, session, operation, epoch);
        return complete(account, session, finishRequest, reportEvent, epoch, input);
    }
}
