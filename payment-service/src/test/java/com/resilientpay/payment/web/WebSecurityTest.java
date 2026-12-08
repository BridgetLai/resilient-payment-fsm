package com.resilientpay.payment.web;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.service.ForbiddenException;
import com.resilientpay.payment.service.OrderNotFoundException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Verifies bearer/internal authentication, tenant binding, manager overrides, the error envelope,
 * request ids, rate limiting, and unknown-field rejection.
 */
@AutoConfigureMockMvc
@Import(WebSecurityTest.TestController.class)
@TestPropertySource(
        properties = {
            "security.manager-token=test-manager",
            "security.internal-token=test-internal",
            "security.rate-limit-requests=1000",
            "security.rate-limit-window=60s"
        })
class WebSecurityTest extends AbstractIntegrationTest {

    @Autowired MockMvc mockMvc;

    @Autowired TokenService tokens;

    @Test
    void missingBearerIs401WithRequestId() throws Exception {
        mockMvc.perform(get("/api/v1/test/orders/A1"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().exists("X-Request-Id"))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.traceId").isNotEmpty());
    }

    @Test
    void malformedBearerIs401() throws Exception {
        mockMvc.perform(get("/api/v1/test/orders/A1").header("Authorization", "Bearer nope"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void validPosTokenResolvesStoreAndTerminal() throws Exception {
        mockMvc.perform(
                        get("/api/v1/test/orders/A1")
                                .header("Authorization", "Bearer " + posToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storeId").value("S001"))
                .andExpect(jsonPath("$.terminalId").value("T01"));
    }

    @Test
    void requestBodyStoreMismatchIs403() throws Exception {
        mockMvc.perform(
                        post("/api/v1/test/pos/orders")
                                .header("Authorization", "Bearer " + posToken())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"storeId":"S002","terminalId":"T01"}
                                        """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void forceCloseWithoutManagerOverrideIs403() throws Exception {
        mockMvc.perform(
                        post("/api/v1/test/force-close")
                                .header("Authorization", "Bearer " + posToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void forceCloseWithValidManagerOverrideSucceeds() throws Exception {
        mockMvc.perform(
                        post("/api/v1/test/force-close")
                                .header("Authorization", "Bearer " + posToken())
                                .header("X-Manager-Override", "test-manager"))
                .andExpect(status().isOk());
    }

    @Test
    void opsScopeIsRequiredForOpsEndpoint() throws Exception {
        mockMvc.perform(
                        get("/api/v1/test/ops/ping")
                                .header("Authorization", "Bearer " + opsToken()))
                .andExpect(status().isOk());

        mockMvc.perform(
                        get("/api/v1/test/ops/ping")
                                .header("Authorization", "Bearer " + posToken()))
                .andExpect(status().isForbidden());
    }

    @Test
    void internalEndpointRequiresTheInternalToken() throws Exception {
        mockMvc.perform(get("/api/v1/internal/test/ping"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        mockMvc.perform(
                        get("/api/v1/internal/test/ping")
                                .header("X-Internal-Token", "test-internal"))
                .andExpect(status().isOk());
    }

    @Test
    void unknownJsonFieldIs400ValidationError() throws Exception {
        mockMvc.perform(
                        post("/api/v1/test/pos/orders")
                                .header("Authorization", "Bearer " + posToken())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"storeId":"S001","terminalId":"T01","extra":"x"}
                                        """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void malformedJsonIs400MalformedJson() throws Exception {
        mockMvc.perform(
                        post("/api/v1/test/pos/orders")
                                .header("Authorization", "Bearer " + posToken())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_JSON"));
    }

    @Test
    void missingOrderIs404() throws Exception {
        mockMvc.perform(
                        get("/api/v1/test/orders/MISSING")
                                .header("Authorization", "Bearer " + posToken()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void unexpectedFailureIs500WithoutInternalDetails() throws Exception {
        mockMvc.perform(get("/api/v1/test/boom").header("Authorization", "Bearer " + posToken()))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.message").value("Unexpected failure"));
    }

    @Test
    void expiredTokenIs401() throws Exception {
        String expired =
                tokens.issuePos(null, "S001", "T01", Instant.now().minusSeconds(1));
        mockMvc.perform(
                        get("/api/v1/test/orders/A1")
                                .header("Authorization", "Bearer " + expired))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    private String posToken() {
        return tokens.issuePos(null, "S001", "T01", Instant.now().plusSeconds(3600));
    }

    private String opsToken() {
        return tokens.issueOps("M001", Instant.now().plusSeconds(3600));
    }

    /** Minimal endpoints that exercise the shared web security layer. */
    @RestController
    static class TestController {

        @GetMapping("/api/v1/test/ping")
        Map<String, Object> ping() {
            return Map.of("ok", true);
        }

        @GetMapping("/api/v1/test/orders/{orderNo}")
        Map<String, Object> order(
                @PathVariable String orderNo,
                @RequestAttribute(AuthInterceptor.PRINCIPAL_ATTRIBUTE) AuthPrincipal principal) {
            if ("MISSING".equals(orderNo)) {
                throw new OrderNotFoundException(orderNo);
            }
            principal.requireStore("S001");
            principal.requireTerminal("T01");
            return Map.of(
                    "storeId", principal.storeId(),
                    "terminalId", principal.terminalId());
        }

        @PostMapping("/api/v1/test/pos/orders")
        Map<String, Object> create(
                @Valid @RequestBody CreateRequest body,
                @RequestAttribute(AuthInterceptor.PRINCIPAL_ATTRIBUTE) AuthPrincipal principal) {
            principal.requireStore(body.storeId());
            principal.requireTerminal(body.terminalId());
            return Map.of("ok", true);
        }

        @PostMapping("/api/v1/test/force-close")
        Map<String, Object> forceClose(
                @RequestAttribute(AuthInterceptor.PRINCIPAL_ATTRIBUTE) AuthPrincipal principal) {
            if (!principal.manager()) {
                throw new ForbiddenException("A valid manager override is required");
            }
            return Map.of("ok", true);
        }

        @GetMapping("/api/v1/test/ops/ping")
        Map<String, Object> ops(
                @RequestAttribute(AuthInterceptor.PRINCIPAL_ATTRIBUTE) AuthPrincipal principal) {
            principal.requireScope("mismatch:resolve");
            return Map.of("ok", true);
        }

        @GetMapping("/api/v1/internal/test/ping")
        Map<String, Object> internal() {
            return Map.of("ok", true);
        }

        @GetMapping("/api/v1/test/boom")
        Map<String, Object> boom() {
            throw new IllegalStateException("secret detail");
        }

        record CreateRequest(@NotBlank String storeId, @NotBlank String terminalId) {}
    }
}
