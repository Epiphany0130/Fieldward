package com.fieldward.realtime;

import com.fieldward.PostgresIntegrationTest;
import com.fieldward.account.AccountPrincipal;
import java.io.ByteArrayInputStream;
import java.util.Map;
import javax.sound.sampled.AudioSystem;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class DesktopQuestionSpeechTest extends PostgresIntegrationTest {
    @Autowired WebApplicationContext context;
    @Autowired JsonMapper json;
    MockMvc http;

    @BeforeEach void login() {
        http = MockMvcBuilders.webAppContextSetup(context).build();
        var principal = mock(AccountPrincipal.class);
        when(principal.accountId()).thenReturn(31L);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal,null));
    }
    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    MockHttpServletResponse speak(String accountId, String question) throws Exception {
        return http.perform(post("/api/desktop-voice/question-audio").contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("accountId",accountId,"question",question)))).andReturn().getResponse();
    }

    @Test @EnabledOnOs(OS.MAC)
    void macRendersNonSilentChineseQuestionWithoutCachingIt() throws Exception {
        var result = speak("31","请说说你怎样核对项目结果？");
        assertThat(result.getStatus()).isEqualTo(200);
        assertThat(result.getHeader("Cache-Control")).contains("no-store");
        assertThat(result.getContentType()).isEqualTo("audio/wav");
        try (var wav = AudioSystem.getAudioInputStream(new ByteArrayInputStream(result.getContentAsByteArray()))) {
            assertThat(wav.getFormat().getSampleRate()).isEqualTo(16000);
            assertThat(wav.getFormat().getSampleSizeInBits()).isEqualTo(16);
            byte[] samples=wav.readAllBytes();
            assertThat(samples.length).isGreaterThan(16000);
            int peak=0;
            for (int i=0;i+1<samples.length;i+=2)
                peak=Math.max(peak,Math.abs((short)((samples[i]&255) | (samples[i+1]<<8))));
            assertThat(peak).isGreaterThan(100);
        }
    }

    @Test void rejectsStaleAccountsAndOverlongOrEmptyQuestionsBeforeLaunchingSpeech() throws Exception {
        assertThat(speak("17","你怎么测试？").getStatus()).isEqualTo(403);
        assertThat(speak("31","  ").getStatus()).isEqualTo(400);
        assertThat(speak("31","字".repeat(501)).getStatus()).isEqualTo(400);
    }
}
