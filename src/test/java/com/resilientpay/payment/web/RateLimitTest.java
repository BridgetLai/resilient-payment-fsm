package com.resilientpay.payment.web;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.resilientpay.payment.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** Verifies the per-credential fixed-window rate limit. */
@AutoConfigureMockMvc
@Import(WebSecurityTest.TestController.class)
@TestPropertySource(
        properties = {
            "security.manager-token=test-manager",
            "security.internal-token=test-internal",
            "security.rate-limit-requests=3",
            "security.rate-limit-window=60s"
        })
class RateLimitTest extends AbstractIntegrationTest {

    @Autowired MockMvc mockMvc;

    @Test
    void exceedingTheCredentialBucketIs429WithRetryAfter() throws Exception {
        String token = "pos-S001-T01";
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get("/api/v1/test/ping").header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk());
        }

        mockMvc.perform(get("/api/v1/test/ping").header("Authorization", "Bearer " + token))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.traceId").isNotEmpty());
    }
}
