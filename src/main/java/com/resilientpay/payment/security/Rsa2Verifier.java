package com.resilientpay.payment.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Objects;

/**
 * RSA2 ({@code SHA256withRSA}) webhook verifier.
 *
 * <p>Verification uses {@link Signature#verify(byte[])}, whose PKCS#1 v1.5 comparison is constant
 * time in the JDK and never short-circuits on the first differing byte. The public key is supplied
 * from configuration, either as an X.509 DER key encoded in base64 or as a PEM document.
 */
public class Rsa2Verifier implements SignatureVerifier {

    private static final String ALGORITHM = "SHA256withRSA";

    private final PublicKey publicKey;

    /**
     * Creates a verifier for a public key.
     *
     * @param publicKey RSA public key
     */
    public Rsa2Verifier(PublicKey publicKey) {
        this.publicKey = Objects.requireNonNull(publicKey, "publicKey must not be null");
    }

    /**
     * Creates a verifier from a configured public key.
     *
     * @param configuredPublicKey X.509 DER key in base64, with or without PEM framing
     * @throws IllegalArgumentException when the key cannot be parsed
     */
    public Rsa2Verifier(String configuredPublicKey) {
        this(parsePublicKey(configuredPublicKey));
    }

    @Override
    public boolean verify(String canonical, String signature) {
        Objects.requireNonNull(canonical, "canonical must not be null");
        byte[] supplied = SignatureVerifier.decode(signature);
        if (supplied == null) {
            return false;
        }
        try {
            Signature verifier = Signature.getInstance(ALGORITHM);
            verifier.initVerify(publicKey);
            verifier.update(canonical.getBytes(StandardCharsets.UTF_8));
            return verifier.verify(supplied);
        } catch (GeneralSecurityException e) {
            // A malformed key length or signature is a verification failure, not a server error.
            return false;
        }
    }

    private static PublicKey parsePublicKey(String configuredPublicKey) {
        Objects.requireNonNull(configuredPublicKey, "publicKey must not be null");
        String base64 =
                configuredPublicKey
                        .replace("-----BEGIN PUBLIC KEY-----", "")
                        .replace("-----END PUBLIC KEY-----", "")
                        .replaceAll("\\s", "");
        if (base64.isEmpty()) {
            throw new IllegalArgumentException("RSA public key must not be blank");
        }
        try {
            byte[] der = Base64.getDecoder().decode(base64);
            KeyFactory keyFactory = KeyFactory.getInstance("RSA");
            return keyFactory.generatePublic(new X509EncodedKeySpec(der));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid RSA public key", e);
        }
    }
}
