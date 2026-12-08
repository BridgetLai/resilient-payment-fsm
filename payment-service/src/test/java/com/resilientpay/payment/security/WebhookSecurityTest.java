package com.resilientpay.payment.security;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.resilientpay.payment.AbstractIntegrationTest;
import com.resilientpay.payment.redis.RedisKeys;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * Exercises the Layer 0 webhook security perimeter against real Redis.
 *
 * <p>The class-level property proves that {@code security.webhook-secret} is bound into the
 * autowired service: if binding failed, the HMAC verifier would not be registered and the service
 * tests would be rejected as unsupported. Nonces live in the shared Redis Testcontainer, so every
 * nonce used here is deleted in {@link #cleanUp()} to keep repeated runs independent.
 */
@TestPropertySource(properties = "security.webhook-secret=dev-secret")
class WebhookSecurityTest extends AbstractIntegrationTest {

    private static final String SECRET = "dev-secret";

    @Autowired
    private WebhookCanonicalizer canonicalizer;

    @Autowired
    private ReplayGuard replayGuard;

    @Autowired
    private WebhookVerificationService webhookVerificationService;

    @Autowired
    private StringRedisTemplate redisTemplate;

    private final HmacSha256Verifier verifier = new HmacSha256Verifier(SECRET);
    private final Instant now = Instant.now();

    @AfterEach
    void cleanUp() {
        redisTemplate.delete(
                List.of(
                        RedisKeys.webhookNonce("n"),
                        RedisKeys.webhookNonce("same"),
                        RedisKeys.webhookNonce("service-nonce"),
                        RedisKeys.webhookNonce("bad-signature-nonce"),
                        RedisKeys.webhookNonce("rsa-nonce"),
                        RedisKeys.webhookNonce("ttl-check-nonce")));
    }

    @Test
    void validHmacPassesAndTamperedBodyFails() {
        var body = "{\"orderNo\":\"A1\"}".getBytes(UTF_8);
        var canonical = canonicalizer.canonicalize("1764800000", "n-1", body);
        var signature = verifier.sign(canonical);
        assertThat(verifier.verify(canonical, signature)).isTrue();
        assertThat(verifier.verify(canonical, signature + "x")).isFalse();
        assertThat(verifier.verify(canonical + "x", signature)).isFalse();
    }

    @Test
    void staleTimestampIsRejected() {
        assertThatThrownBy(
                        () ->
                                replayGuard.checkAndStore(
                                        now.minusSeconds(301).getEpochSecond(), "n"))
                .isInstanceOf(ReplayRejectedException.class);
    }

    @Test
    void futureTimestampOutsideWindowIsRejected() {
        assertThatThrownBy(
                        () ->
                                replayGuard.checkAndStore(
                                        now.plusSeconds(301).getEpochSecond(), "n"))
                .isInstanceOf(ReplayRejectedException.class);
    }

    @Test
    void nonceCannotBeReused() {
        replayGuard.checkAndStore(now.getEpochSecond(), "same");
        assertThatThrownBy(() -> replayGuard.checkAndStore(now.getEpochSecond(), "same"))
                .isInstanceOf(ReplayRejectedException.class);
    }

    @Test
    void nonceOutlivesFutureDatedTimestampUntilItExpires() {
        // A timestamp at the forward edge is valid for 600 s from now, so its nonce must last
        // at least that long; otherwise a replay could pass the timestamp check after expiry.
        replayGuard.checkAndStore(
                now.plusSeconds(ReplayGuard.WINDOW_SECONDS).getEpochSecond(), "ttl-check-nonce");

        Long ttlSeconds =
                redisTemplate.getExpire(
                        RedisKeys.webhookNonce("ttl-check-nonce"), TimeUnit.SECONDS);
        assertThat(ttlSeconds)
                .isNotNull()
                // Redis rounds the remaining TTL down, so allow one second of rounding.
                .isGreaterThanOrEqualTo(2 * ReplayGuard.WINDOW_SECONDS - 1);
    }

    @Test
    void rsa2VerifiesSignatureAndRejectsTampering() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();
        var rsa = new Rsa2Verifier(keyPair.getPublic());

        var canonical =
                canonicalizer.canonicalize(
                        "1764800000", "rsa-nonce", "{\"orderNo\":\"A1\"}".getBytes(UTF_8));
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(keyPair.getPrivate());
        signer.update(canonical.getBytes(UTF_8));
        var signature = Base64.getEncoder().encodeToString(signer.sign());

        assertThat(rsa.verify(canonical, signature)).isTrue();
        assertThat(rsa.verify(canonical, signature + "x")).isFalse();
        assertThat(rsa.verify(canonical + "x", signature)).isFalse();
    }

    @Test
    void serviceUsesConfiguredAlgorithmAndIgnoresPayloadSignType() {
        var timestamp = String.valueOf(Instant.now().getEpochSecond());
        // The payload claims RSA2; the service must use the configured/header algorithm instead.
        var body = "{\"orderNo\":\"A1\",\"sign_type\":\"RSA2\"}".getBytes(UTF_8);
        var canonical = canonicalizer.canonicalize(timestamp, "service-nonce", body);
        var signature = verifier.sign(canonical);

        var verified =
                webhookVerificationService.verify(
                        new WebhookHeaders(
                                signature, "HMAC_SHA256", timestamp, "service-nonce", "key-1"),
                        body);
        assertThat(verified.algorithm()).isEqualTo("HMAC_SHA256");
        assertThat(verified.nonce()).isEqualTo("service-nonce");

        assertThatThrownBy(
                        () ->
                                webhookVerificationService.verify(
                                        new WebhookHeaders(
                                                signature,
                                                "RSA2",
                                                timestamp,
                                                "service-nonce",
                                                "key-1"),
                                        body))
                .isInstanceOf(SignatureVerificationException.class);
    }

    @Test
    void badSignatureIsRejectedBeforeNonceIsStored() {
        var timestamp = String.valueOf(Instant.now().getEpochSecond());
        var body = "{\"orderNo\":\"A1\"}".getBytes(UTF_8);

        assertThatThrownBy(
                        () ->
                                webhookVerificationService.verify(
                                        new WebhookHeaders(
                                                "deadbeef",
                                                "HMAC_SHA256",
                                                timestamp,
                                                "bad-signature-nonce",
                                                "key-1"),
                                        body))
                .isInstanceOf(SignatureVerificationException.class);

        assertThat(redisTemplate.hasKey(RedisKeys.webhookNonce("bad-signature-nonce")))
                .isFalse();
    }
}
