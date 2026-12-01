package com.hmall.common.connector;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;

/** Request authentication for trade-to-item inventory commands, separate from read-only connectors. */
public final class InventoryCommandSignature {
    private InventoryCommandSignature() { }
    public static String sign(String secret, String method, String path, String timestamp, String nonce, byte[] body) {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException("库存服务签名密钥需要至少 32 字节");
        }
        try {
            String digest = hex(MessageDigest.getInstance("SHA-256").digest(body));
            String canonical = method + "\n" + path + "\n" + timestamp + "\n" + nonce + "\n" + digest;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return hex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException error) { throw new IllegalStateException(error); }
    }
    public static boolean verify(String secret, String method, String path, String timestamp, String nonce,
                                 byte[] body, String signature, long nowEpochSeconds) {
        if (timestamp == null || !timestamp.matches("[0-9]{1,12}") || nonce == null
                || !nonce.matches("[A-Za-z0-9-]{8,64}") || signature == null || !signature.matches("[0-9a-f]{64}")
                || body == null || body.length > 65536) return false;
        try {
            long issued = Long.parseLong(timestamp);
            if (issued < nowEpochSeconds - 300 || issued > nowEpochSeconds + 300) return false;
            String expected = sign(secret, method, path, timestamp, nonce, body);
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), signature.getBytes(StandardCharsets.US_ASCII));
        } catch (IllegalArgumentException error) { return false; }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format("%02x", value & 0xff));
        return result.toString();
    }
}
