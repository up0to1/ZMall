package com.hmall.common.connector;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/** Opaque continuation cursor with a fixed resource stream, high-water id and tenant/store range hash. */
public final class ConnectorCursorCodec {
    private ConnectorCursorCodec() { }

    public static final class Position {
        private final long afterId, highWaterId;
        private Position(long afterId, long highWaterId) { this.afterId = afterId; this.highWaterId = highWaterId; }
        public long getAfterId() { return afterId; }
        public long getHighWaterId() { return highWaterId; }
    }

    public static String encode(String resource, ConnectorAccessContext context, long afterId, long highWaterId) {
        return encode(resource, context, afterId, highWaterId, "");
    }

    /** Encodes a query-range-bound cursor for resources whose result set depends on filters. */
    public static String encode(String resource, ConnectorAccessContext context, long afterId, long highWaterId,
                                String rangeKey) {
        validateResource(resource);
        validateRangeKey(rangeKey);
        if (context == null || afterId < 0 || highWaterId <= 0 || afterId >= highWaterId) {
            throw new IllegalArgumentException("Invalid connector cursor range");
        }
        String version = rangeKey.isEmpty() ? "v1" : "v2";
        String payload = version + "\n" + resource + "\n" + afterId + "\n" + highWaterId + "\n"
                + rangeHash(resource, context, rangeKey);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }

    public static Position decode(String cursor, String expectedResource, ConnectorAccessContext context) {
        return decode(cursor, expectedResource, context, "");
    }

    /** Rejects cursors minted for a different filter window, even for the same store and stream. */
    public static Position decode(String cursor, String expectedResource, ConnectorAccessContext context,
                                  String rangeKey) {
        validateResource(expectedResource);
        validateRangeKey(rangeKey);
        if (cursor == null || cursor.length() > 512 || context == null) throw new IllegalArgumentException("Invalid connector cursor");
        try {
            String payload = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            String[] parts = payload.split("\\n", -1);
            String expectedVersion = rangeKey.isEmpty() ? "v1" : "v2";
            if (parts.length != 5 || !expectedVersion.equals(parts[0]) || !expectedResource.equals(parts[1])
                    || !parts[2].matches("0|[1-9][0-9]{0,18}") || !parts[3].matches("[1-9][0-9]{0,18}")) {
                throw new IllegalArgumentException("Invalid connector cursor");
            }
            long afterId = Long.parseLong(parts[2]), highWaterId = Long.parseLong(parts[3]);
            if (afterId >= highWaterId || !MessageDigest.isEqual(parts[4].getBytes(StandardCharsets.US_ASCII),
                    rangeHash(expectedResource, context, rangeKey).getBytes(StandardCharsets.US_ASCII))) {
                throw new IllegalArgumentException("Invalid connector cursor");
            }
            return new Position(afterId, highWaterId);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid connector cursor");
        }
    }

    private static String rangeHash(String resource, ConnectorAccessContext context, String rangeKey) {
        String scope = resource + "\n" + context.getMerchantId() + "\n" + context.getStoreId()
                + (rangeKey.isEmpty() ? "" : "\n" + rangeKey);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(scope.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte value : digest) hex.append(String.format("%02x", value & 0xff));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static void validateResource(String resource) {
        if (resource == null || !resource.matches("[a-z][a-z0-9_-]{0,31}")) {
            throw new IllegalArgumentException("Invalid connector resource");
        }
    }

    private static void validateRangeKey(String rangeKey) {
        if (rangeKey == null || rangeKey.length() > 1024 || rangeKey.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid connector cursor range key");
        }
    }
}
