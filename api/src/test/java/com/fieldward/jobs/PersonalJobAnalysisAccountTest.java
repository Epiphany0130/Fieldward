package com.fieldward.jobs;
import com.fieldward.account.AccountPrincipal;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
class PersonalJobAnalysisAccountTest {
 @Test void rejectStaleAccountBeforeCharging() {
    var service=mock(PersonalJobAnalysisService.class); var principal=mock(AccountPrincipal.class);
    when(principal.accountId()).thenReturn(2L);
    var controller=new PersonalJobAnalysisController(service,1,10,true);
    assertThatThrownBy(() -> controller.analyze(principal,7,new PersonalJobAnalysisController.Input("1"))).isInstanceOf(ResponseStatusException.class);
    verifyNoInteractions(service);
 }
}
