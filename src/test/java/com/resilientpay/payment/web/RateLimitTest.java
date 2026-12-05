package com.resilientpay.payment.web;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.resilientpay.payment.AbstractIntegrationTest;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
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

    @Autowired TokenService tokens;

    @Test
    void exceedingTheCredentialBucketIs429WithRetryAfter() throws Exception {
        String token = tokens.issuePos(null, "S001", "T01", Instant.now().plusSeconds(3600));
        String body = "{\"storeId\":\"S001\",\"terminalId\":\"T01\"}";
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(
                            post("/api/v1/test/pos/orders")
                                    .header("Authorization", "Bearer " + token)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(body))
                    .andExpect(status().isOk());
        }

        mockMvc.perform(
                        post("/api/v1/test/pos/orders")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.traceId").isNotEmpty());
    }
}
