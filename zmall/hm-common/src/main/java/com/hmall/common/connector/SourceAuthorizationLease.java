package com.hmall.common.connector;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Set;
import java.util.TreeSet;

public final class SourceAuthorizationLease {
    private final long expiresAt;

    private SourceAuthorizationLease(long expiresAt) {
        this.expiresAt = expiresAt;
    }

    public static String binding(String instance, Long actor, String merchant, String capability,
                                 String purpose, Set<String> fields, String correlation, String decision) {
        return String.join("\n", instance, String.valueOf(actor), merchant, capability, purpose,
                String.join(",", new TreeSet<>(fields)), correlation, decision);
    }

    public static String issue(String secret, String binding, Instant checkedAt) {
        String payload = (checkedAt.toEpochMilli() + 5000L) + "." + digest(binding);
        return payload + "." + sign(secret, payload);
    }

    public static SourceAuthorizationLease verify(String secret, String token, String binding) {
        if (token == null || token.length() > 256) throw new SecurityException("Missing authorization lease");
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || !digest(binding).equals(parts[1])
                || !MessageDigest.isEqual(sign(secret, parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII),
                parts[2].getBytes(StandardCharsets.US_ASCII))) {
            throw new SecurityException("Authorization lease binding or signature mismatch");
        }
        final long expiry;
        try {
            expiry = Long.parseLong(parts[0]);
        } catch (NumberFormatException malformed) {
            throw new SecurityException("Invalid authorization lease expiry", malformed);
        }
        SourceAuthorizationLease lease = new SourceAuthorizationLease(expiry);
        lease.requireValid();
        return lease;
    }

    public void requireValid() {
        long remaining = expiresAt - System.currentTimeMillis();
        if (remaining <= 0 || remaining > 5000) throw new SecurityException("Authorization lease expired");
    }

    private static String digest(String value) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private static String sign(String secret, String payload) {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new SecurityException("Authorization lease secret is not configured");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return hex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new IllegalStateException("HMAC unavailable", error);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder encoded = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) encoded.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
        return encoded.toString();
    }
}
