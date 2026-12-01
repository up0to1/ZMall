package com.hmall.user.authority;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/** Canonical HMAC-SHA256 format shared with the trusted Mall Work service client. */
public final class SourceAuthSignature {
    private SourceAuthSignature() { }

    public static String sign(String clientId, String method, String path, String timestamp, String nonce,
                              byte[] body, String secret) {
        try {
            String bodyHash = hex(MessageDigest.getInstance("SHA-256").digest(body));
            String canonical = clientId + "\n" + method.toUpperCase(Locale.ROOT) + "\n" + path + "\n"
                    + timestamp + "\n" + nonce + "\n" + bodyHash;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return hex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Unable to create source authorization signature", e);
        }
    }

    public static boolean constantTimeEquals(String expectedHex, String suppliedHex) {
        if (expectedHex == null || suppliedHex == null || !expectedHex.matches("[0-9a-f]{64}")
                || !suppliedHex.matches("[0-9a-fA-F]{64}")) {
            return false;
        }
        byte[] expected = decodeHex(expectedHex);
        byte[] supplied = decodeHex(suppliedHex.toLowerCase(Locale.ROOT));
        return MessageDigest.isEqual(expected, supplied);
    }

    private static byte[] decodeHex(String value) {
        byte[] bytes = new byte[value.length() / 2];
        for (int i = 0; i < value.length(); i += 2) {
            bytes[i / 2] = (byte) Integer.parseInt(value.substring(i, i + 2), 16);
        }
        return bytes;
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        return result.toString();
    }
}
