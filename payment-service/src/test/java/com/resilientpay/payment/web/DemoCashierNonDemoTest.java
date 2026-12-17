package com.resilientpay.payment.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.service.DemoCashierService;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** Verifies the demo cashier endpoints do not bypass auth or exist outside the demo profile. */
@AutoConfigureMockMvc
@TestPropertySource(properties = {"security.rate-limit-requests=10000"})
class DemoCashierNonDemoTest extends AbstractIntegrationTest {

    @Autowired MockMvc mockMvc;

    @Autowired TokenService tokens;

    @Autowired ApplicationContext context;

    @Test
    void unauthenticatedDemoRequestIs401WithoutDemoProfile() throws Exception {
        mockMvc.perform(
                        post("/api/v1/demo/cashier/session")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"storeId\":\"S001\",\"terminalId\":\"T01\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void authenticatedDemoRequestIs404WithoutDemoProfile() throws Exception {
        String token = tokens.issuePos(null, "S001", "T01", Instant.now().plusSeconds(3600));
        mockMvc.perform(
                        post("/api/v1/demo/cashier/session")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"storeId\":\"S001\",\"terminalId\":\"T01\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void demoCashierServiceIsNotRegisteredWithoutDemoProfile() {
        assertThat(context.getBeanNamesForType(DemoCashierService.class)).isEmpty();
    }
}
