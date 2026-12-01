package com.hmall.common.connector;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Objects;

/** HMAC verifier for read-only store connector requests; replay storage is an explicit caller responsibility. */
public final class ConnectorSignatureVerifier {
    private ConnectorSignatureVerifier() { }

    public static String sign(String secret, String method, String pathAndQuery, String timestamp, String nonce, byte[] body) {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException("Connector key must contain at least 32 bytes");
        }
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(pathAndQuery, "pathAndQuery");
        Objects.requireNonNull(timestamp, "timestamp");
        Objects.requireNonNull(nonce, "nonce");
        Objects.requireNonNull(body, "body");
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(body);
            String canonical = method.toUpperCase(java.util.Locale.ROOT) + "\n" + pathAndQuery + "\n"
                    + timestamp + "\n" + nonce + "\n" + hex(digest);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return hex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", error);
        }
    }

    public static boolean verify(String secret, String method, String pathAndQuery, String timestamp, String nonce,
                                 byte[] body, String signature, long nowEpochSeconds) {
        if (timestamp == null || !timestamp.matches("[0-9]{1,12}")
                || nonce == null || !nonce.matches("[A-Za-z0-9_-]{16,128}")
                || signature == null || !signature.matches("[0-9a-f]{64}")
                || body == null || body.length > 65536) return false;
        try {
            long issued = Long.parseLong(timestamp);
            if (issued < nowEpochSeconds - 300 || issued > nowEpochSeconds + 300) return false;
            String expected = sign(secret, method, pathAndQuery, timestamp, nonce, body);
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), signature.getBytes(StandardCharsets.US_ASCII));
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format("%02x", value & 0xff));
        return result.toString();
    }
}
