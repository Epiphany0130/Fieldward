package com.fieldward.mentor;

import com.fieldward.account.AccountPrincipal;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.*;

class DiagnosisReportControllerTest {
    @Test void getUsesAuthenticatedAccount() {
        var reports = mock(DiagnosisReports.class);
        var account = mock(AccountPrincipal.class);
        when(account.accountId()).thenReturn(42L);
        var id = UUID.randomUUID();
        new DiagnosisReportController(reports).get(account, id);
        verify(reports).get(42, id);
    }
}
