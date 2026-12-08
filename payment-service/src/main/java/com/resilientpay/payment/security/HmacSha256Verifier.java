package com.resilientpay.payment.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * HMAC-SHA256 webhook verifier.
 *
 * <p>The expected digest is recomputed from the canonical string and compared with
 * {@link MessageDigest#isEqual(byte[], byte[])} so verification time does not depend on where the
 * supplied signature first differs. A fresh {@link Mac} instance is created per call because Mac
 * objects are not thread-safe.
 */
public class HmacSha256Verifier implements SignatureVerifier {

    private static final String ALGORITHM = "HmacSHA256";

    private final byte[] secret;

    /**
     * Creates a verifier for a shared secret.
     *
     * @param secret secret bytes; must not be null
     */
    public HmacSha256Verifier(byte[] secret) {
        Objects.requireNonNull(secret, "secret must not be null");
        this.secret = secret.clone();
    }

    /**
     * Creates a verifier for a shared secret decoded as UTF-8.
     *
     * @param secret shared secret text
     */
    public HmacSha256Verifier(String secret) {
        this(Objects.requireNonNull(secret, "secret must not be null").getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public boolean verify(String canonical, String signature) {
        Objects.requireNonNull(canonical, "canonical must not be null");
        byte[] supplied = SignatureVerifier.decode(signature);
        if (supplied == null) {
            return false;
        }
        byte[] expected = digest(canonical);
        return MessageDigest.isEqual(expected, supplied);
    }

    /**
     * Signs a canonical string with this verifier's secret.
     *
     * <p>Used by tests and demo tooling to produce gateway-style signatures.
     *
     * @param canonical canonical string built by {@link WebhookCanonicalizer}
     * @return lowercase hexadecimal HMAC-SHA256 digest
     */
    public String sign(String canonical) {
        Objects.requireNonNull(canonical, "canonical must not be null");
        return HexFormat.of().formatHex(digest(canonical));
    }

    private byte[] digest(String canonical) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(secret, ALGORITHM));
            return mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }
}
