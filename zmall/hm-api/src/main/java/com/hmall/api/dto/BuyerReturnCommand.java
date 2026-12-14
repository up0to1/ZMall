package com.hmall.api.dto;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

public final class BuyerReturnCommand {
    private final JsonNode data;
    private final String action;
    private final long orderId;
    private final long packageId;
    private final Map<Long, Integer> lines;

    private BuyerReturnCommand(JsonNode data, String action, long orderId, long packageId, Map<Long, Integer> lines) {
        this.data = data;
        this.action = action;
        this.orderId = orderId;
        this.packageId = packageId;
        this.lines = lines;
    }

    public static BuyerReturnCommand parse(JsonNode data) {
        String action = text(data.path("action"), 8);
        long orderId = id(data.path("order_id"));
        long packageId = id(data.path("package_id"));
        Map<Long, Integer> lines = Map.of();
        switch (action) {
            case "list":
            case "refunds":
                fields(data, Set.of("action", "order_id", "package_id"));
                break;
            case "open":
                fields(data, Set.of("action", "order_id", "package_id", "approved", "request_key", "reason", "lines"));
                approved(data);
                key(data.path("request_key"));
                text(data.path("reason"), 500);
                lines = lines(data.path("lines"));
                break;
            case "waybill":
                fields(data, Set.of("action", "order_id", "package_id", "approved", "case_id", "version", "carrier", "tracking_number"));
                approved(data);
                id(data.path("case_id"));
                version(data.path("version"));
                text(data.path("carrier"), 100);
                text(data.path("tracking_number"), 80);
                break;
            case "withdraw":
                fields(data, Set.of("action", "order_id", "package_id", "approved", "case_id", "version"));
                approved(data);
                id(data.path("case_id"));
                version(data.path("version"));
                break;
            default:
                throw invalid();
        }
        return new BuyerReturnCommand(data, action, orderId, packageId, lines);
    }

    public String getAction() { return action; }
    public long getOrderId() { return orderId; }
    public long getPackageId() { return packageId; }
    public long getCaseId() { return id(data.path("case_id")); }
    public long getVersion() { return version(data.path("version")); }
    public String getRequestKey() { return key(data.path("request_key")); }
    public String getReason() { return text(data.path("reason"), 500); }
    public String getCarrier() { return text(data.path("carrier"), 100); }
    public String getTrackingNumber() { return text(data.path("tracking_number"), 80); }
    public Map<Long, Integer> getLines() { return lines; }

    public static void fields(JsonNode data, Set<String> expected) {
        if (!data.isObject() || data.size() != expected.size()) throw invalid();
        Iterator<String> fields = data.fieldNames();
        while (fields.hasNext()) if (!expected.contains(fields.next())) throw invalid();
    }

    public static void approved(JsonNode data) {
        if (!data.path("approved").isBoolean() || !data.get("approved").booleanValue()) throw invalid();
    }

    public static long id(JsonNode value) {
        if (!value.isTextual() || !value.textValue().matches("[1-9][0-9]{0,18}")) throw invalid();
        return Long.parseLong(value.textValue());
    }

    public static long version(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0) throw invalid();
        return value.longValue();
    }

    public static String key(JsonNode value) {
        if (!value.isTextual() || !value.textValue().matches("[A-Za-z0-9_.-]{8,80}")) throw invalid();
        return value.textValue();
    }

    public static Map<Long, Integer> lines(JsonNode value) {
        if (!value.isArray() || value.isEmpty() || value.size() > 100) throw invalid();
        Map<Long, Integer> result = new TreeMap<>();
        for (JsonNode line : value) {
            fields(line, Set.of("order_detail_id", "quantity"));
            long id = id(line.path("order_detail_id"));
            JsonNode amount = line.path("quantity");
            if (!amount.isInt() || amount.intValue() <= 0 || result.putIfAbsent(id, amount.intValue()) != null) throw invalid();
        }
        return Map.copyOf(result);
    }

    private static String text(JsonNode value, int max) {
        if (!value.isTextual()) throw invalid();
        String text = value.textValue().strip();
        if (text.isEmpty() || text.length() > max || text.codePoints().anyMatch(Character::isISOControl)) throw invalid();
        return text;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid return request");
    }
}
