package com.fieldward.realtime;

import com.fieldward.PostgresIntegrationTest;
import com.fieldward.credits.CreditService;
import jakarta.servlet.Filter;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ActiveProfiles("local-interview")
@SpringBootTest(properties = {"server.address=127.0.0.1", "fieldward.credits.ai-points=3",
    "fieldward.jobs.lever-china-enabled=false", "fieldward.admin.email=", "fieldward.admin.password=", "fieldward.mentor.api-key="})
class LocalCallCreditTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired CreditService credits;
    @Autowired RealtimeSessionService sessions;
    @Autowired WebApplicationContext context;
    @Autowired Filter springSecurityFilterChain;
    @Autowired PasswordEncoder passwords;
    @Autowired JsonMapper json;

    @Test void connectedCallShowsCurrentBalanceAndWarnsOnlyBelowOneMoreReservation() throws Exception {
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(springSecurityFilterChain).build();
        String email = UUID.randomUUID() + "@test.invalid";
        long owner = db.queryForObject("INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'Student',?,'STUDENT') RETURNING id",
                Long.class, email, passwords.encode("test-password"));
        var session = new MockHttpSession();
        var csrf = json.readTree(mvc.perform(get("/api/auth/csrf").session(session)).andReturn().getResponse().getContentAsString());
        session = (MockHttpSession) mvc.perform(post("/api/auth/login").session(session)
                .header(csrf.get("headerName").asString(), csrf.get("token").asString())
                .contentType("application/json").content(json.writeValueAsString(java.util.Map.of("email",email,"password","test-password"))))
                .andExpect(status().isOk()).andReturn().getRequest().getSession(false);
        String path = "/api/realtime/call-credits";
        db.update("DELETE FROM credit_stage_reserves WHERE account_id=?", owner);
        db.update("UPDATE credit_accounts SET balance=10 WHERE account_id=?", owner);
        credits.protect(owner, "INTERVIEW", 4);
        var active = sessions.start(owner, "DIAGNOSIS", "PHONE", UUID.randomUUID().toString());
        sessions.checkpoint(owner, active.id(), 1, "待继续的要点");
        mvc.perform(get(path).session(session).param("accountId", Long.toString(owner)).param("stage","DIAGNOSIS"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.balance").value(10)).andExpect(jsonPath("$.available").value(3))
                .andExpect(jsonPath("$.nextCost").value(3)).andExpect(jsonPath("$.low").value(false));
        credits.reserve(owner, "call-other-" + owner, "FREE", 1);
        mvc.perform(get(path).session(session).param("accountId", Long.toString(owner)).param("stage","DIAGNOSIS"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(2)).andExpect(jsonPath("$.low").value(true));
        mvc.perform(get(path).session(session).param("accountId", Long.toString(owner)).param("stage","INTERVIEW"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(6)).andExpect(jsonPath("$.low").value(false));
        mvc.perform(get(path).session(session).param("accountId", Long.toString(owner + 1)).param("stage","DIAGNOSIS"))
                .andExpect(status().isForbidden());
        assertThat(sessions.get(owner, active.id()).summary()).isEqualTo("待继续的要点");
        assertThat(db.queryForObject("SELECT status FROM credit_reservations WHERE request_id=?",String.class,"realtime:"+active.id()+":0")).isEqualTo("ACTIVE");
        sessions.finish(owner,active.id(),"credit-finish-" + owner);
        assertThat(db.queryForObject("SELECT count(*) FROM credit_ledger WHERE account_id=? AND kind='CONSUME'", Integer.class, owner)).isOne();
    }
}
