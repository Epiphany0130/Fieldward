package com.fieldward.mentor;

import com.fieldward.PostgresIntegrationTest;
import com.fieldward.account.AccountPrincipal;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CareerAccountBindingTest extends PostgresIntegrationTest {
    @Autowired CareerController career;
    @Autowired DirectionChangeController changes;
    @Test void delayedWritesCannotOperateOnNewSessionAccount() {
        AccountPrincipal current=mock(AccountPrincipal.class);
        when(current.accountId()).thenReturn(2L);
        assertThatThrownBy(() -> career.explore(current, new CareerController.AccountInput("1")))
            .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(403));
        assertThatThrownBy(() -> changes.propose(current, new DirectionChangeController.Request("1", "java-backend")))
            .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(403));
        assertThatThrownBy(() -> changes.confirm(current, UUID.randomUUID(), new CareerController.AccountInput("1")))
            .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(403));
    }
}
