package com.fieldward.realtime;

import com.fieldward.account.AccountPrincipal;
import jakarta.validation.Validation;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class PublicCheckpointTest {
    private final JsonMapper json = JsonMapper.builder().build();

    @Test void rejectsLegacyTranscriptAndStoresOnlyTheServerProgressLabel() {
        var raw = json.readValue("""
                {"revision":1,"summary":"我的完整逐字回答"}
                """, RealtimeController.Checkpoint.class);
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            assertThat(factory.getValidator().validate(raw)).isNotEmpty();
        }
        var progress = json.readValue("""
                {"revision":1,"stage":"ANSWER_RECEIVED","summary":"我的完整逐字回答"}
                """, RealtimeController.Checkpoint.class);
        var sessions = mock(RealtimeSessionService.class);
        var controller = new RealtimeController(sessions, mock(RealtimeAuthorization.class), null, true);
        var account = mock(AccountPrincipal.class);
        when(account.accountId()).thenReturn(7L);
        var id = UUID.randomUUID();
        controller.checkpoint(account, id, progress);
        verify(sessions).checkpoint(7L, id, 1, "已收到本轮回答");
    }
}
