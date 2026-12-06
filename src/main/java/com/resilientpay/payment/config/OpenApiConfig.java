package com.resilientpay.payment.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * OpenAPI metadata for the generated Swagger UI.
 *
 * <p>The bearer scheme is an HMAC-signed compact token minted for a POS or operations caller.
 * Webhook endpoints instead authenticate with signature headers; internal endpoints also accept
 * the operations bearer token.
 */
@Configuration
public class OpenApiConfig {

    private static final String BEARER_SCHEME = "bearerAuth";

    @Bean
    public OpenAPI paymentOpenApi() {
        return new OpenAPI()
                .info(
                        new Info()
                                .title("Resilient Payment FSM API")
                                .version("v1")
                                .description(
                                        "Offline POS payment, refund, webhook, and internal "
                                                + "operations API"))
                .components(
                        new Components()
                                .addSecuritySchemes(
                                        BEARER_SCHEME,
                                        new SecurityScheme()
                                                .type(SecurityScheme.Type.HTTP)
                                                .scheme("bearer")
                                                .bearerFormat("HMAC-signed compact token")))
                .addSecurityItem(new SecurityRequirement().addList(BEARER_SCHEME));
    }
}
