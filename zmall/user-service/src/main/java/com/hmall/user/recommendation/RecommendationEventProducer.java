package com.hmall.user.recommendation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.user.authority.SourceAuthProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class RecommendationEventProducer {
    public static final String POLICY = "mallwork-behavior-interest-v1";
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final SourceAuthProperties properties;
    private final TransactionTemplate transactions;
    private final SourceEventSender sender;

    public RecommendationEventProducer(JdbcTemplate jdbc, ObjectMapper mapper, SourceAuthProperties properties,
                                       PlatformTransactionManager manager, SourceEventSender sender) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.properties = properties;
        this.transactions = new TransactionTemplate(manager);
        this.sender = sender;
    }

    private String instance() {
        String value = properties.getInstanceId();
        if (value == null || !value.matches("[A-Za-z0-9._-]{1,96}")) {
            throw new IllegalStateException("Invalid source instance");
        }
        return value;
    }

    public void changeConsent(long user, long store, boolean consent) {
        if (user <= 0 || store <= 0) throw new IllegalArgumentException("Invalid consent");
        if (consent) sender.requireConfigured();
        transactions.execute(status -> {
            Map<String,Object> account = lockAccount(user);
            if (consent && !activeAccount(account)) throw new SourceAccountDenied();
            Map<String,Object> sync = lockSync(user);
            if (consent && sync != null && !sameAccount(account, sync)) throw new SourceAccountDenied();
            if (consent && sync != null && (Boolean.TRUE.equals(sync.get("revoke_pending")) || !Boolean.TRUE.equals(sync.get("active"))))
                throw new SyncConflict();
            jdbc.update("INSERT IGNORE INTO recommendation_source_consent "
                            + "(instance_id,user_id,store_id,policy_version) VALUES (?,?,?,?)",
                    instance(), user, store, POLICY);
            lockConsent(user, store);
            jdbc.update("UPDATE recommendation_source_consent SET consent_active=?,"
                            + "revision=revision+1,policy_version=?,updated_at=CURRENT_TIMESTAMP(6) "
                            + "WHERE instance_id=? AND user_id=? AND store_id=?",
                    consent, POLICY, instance(), user, store);
            jdbc.update("UPDATE recommendation_source_outbox SET state='CANCELLED',payload='' "
                            + "WHERE instance_id=? AND user_id=? AND store_id=? AND state='PENDING'",
                    instance(), user, store);
            if (!consent && sync != null) {
                jdbc.update("UPDATE recommendation_source_sync SET active=FALSE,revoke_pending=TRUE,revision=revision+1 WHERE instance_id=? AND user_id=?", instance(), user);
                jdbc.update("UPDATE recommendation_source_outbox SET state='CANCELLED',payload='' WHERE instance_id=? AND user_id=? AND state='PENDING'", instance(), user);
            }
            return null;
        });
        if (!consent) flushRevocation(user);
    }

    public static class SyncConflict extends RuntimeException { }
    public static class SourceAccountDenied extends RuntimeException { }

    private Map<String,Object> lockAccount(long user) {
        List<Map<String,Object>> rows = jdbc.queryForList("SELECT id,password,status,role,authority_version FROM `user` WHERE id=? FOR UPDATE", user);
        return rows.size() == 1 ? rows.get(0) : null;
    }

    private boolean activeAccount(Map<String,Object> account) {
        return account != null && account.get("status") instanceof Number
                && ((Number) account.get("status")).intValue() == 1
                && account.get("role") instanceof Number && ((Number) account.get("role")).intValue() >= 1
                && ((Number) account.get("role")).intValue() <= 3
                && account.get("authority_version") instanceof Number
                && ((Number) account.get("authority_version")).longValue() > 0
                && account.get("password") instanceof String && !((String) account.get("password")).isEmpty();
    }

    private String passwordVersion(Map<String,Object> account) {
        try {
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(((String) account.get("password")).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    private boolean sameAccount(Map<String,Object> account, Map<String,Object> sync) {
        return activeAccount(account) && sync.get("account_version") instanceof Number
                && ((Number) account.get("authority_version")).longValue() == ((Number) sync.get("account_version")).longValue()
                && sync.get("account_role") instanceof Number
                && ((Number) account.get("role")).intValue() == ((Number) sync.get("account_role")).intValue()
                && passwordVersion(account).equals(sync.get("password_version"));
    }

    private void fenceAccount(long user) {
        jdbc.update("UPDATE recommendation_source_sync SET active=FALSE,revoke_pending=TRUE,revision=revision+1 WHERE instance_id=? AND user_id=?", instance(), user);
        jdbc.update("UPDATE recommendation_source_consent SET consent_active=FALSE,revision=revision+1 WHERE instance_id=? AND user_id=?", instance(), user);
        jdbc.update("UPDATE recommendation_source_outbox SET state='CANCELLED',payload='' WHERE instance_id=? AND user_id=? AND state='PENDING'", instance(), user);
    }

    private Map<String,Object> lockSync(long user) {
        List<Map<String,Object>> rows = jdbc.queryForList("SELECT * FROM recommendation_source_sync WHERE instance_id=? AND user_id=? FOR UPDATE", instance(), user);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String,Object> synchronize(long user, String client, String buyer, String operation, long expected, List<Long> stores) {
        if (user <= 0 || buyer == null || !buyer.matches("[A-Za-z0-9_-]{1,128}")
                || !("reset".equals(operation) || "activate".equals(operation))
                || ("activate".equals(operation) == stores.isEmpty()) || expected < 0) throw new IllegalArgumentException();
        sender.requireConfigured();
        return transactions.execute(status -> {
            Map<String,Object> account = lockAccount(user);
            if (!activeAccount(account)) throw new SourceAccountDenied();
            jdbc.update("INSERT IGNORE INTO recommendation_source_sync (instance_id,user_id,client_id,buyer_id) VALUES (?,?,?,?)", instance(), user, client, buyer);
            Map<String,Object> row = lockSync(user);
            if (!client.equals(row.get("client_id")) || !buyer.equals(row.get("buyer_id")) || Boolean.TRUE.equals(row.get("revoke_pending"))) throw new SyncConflict();
            long revision = ((Number) row.get("revision")).longValue();
            boolean activate = "activate".equals(operation);
            if (activate && (expected != revision || Boolean.TRUE.equals(row.get("active")) || !sameAccount(account, row))) throw new SyncConflict();
            jdbc.update("UPDATE recommendation_source_sync SET active=?,revision=revision+1,account_version=?,account_role=?,password_version=? WHERE instance_id=? AND user_id=?",
                    activate, account.get("authority_version"), account.get("role"), passwordVersion(account), instance(), user);
            jdbc.update("UPDATE recommendation_source_consent SET consent_active=FALSE,revision=revision+1 WHERE instance_id=? AND user_id=?", instance(), user);
            jdbc.update("UPDATE recommendation_source_outbox SET state='CANCELLED',payload='' WHERE instance_id=? AND user_id=? AND state='PENDING'", instance(), user);
            for (Long store : stores) {
                if (store == null || store <= 0) throw new IllegalArgumentException();
                jdbc.update("INSERT INTO recommendation_source_consent (instance_id,user_id,store_id,policy_version,consent_active,revision) VALUES (?,?,?,?,TRUE,1) "
                        + "ON DUPLICATE KEY UPDATE consent_active=TRUE,revision=revision+1,policy_version=VALUES(policy_version)", instance(), user, store, POLICY);
            }
            return Map.of("revision", revision + 1, "enabled", activate);
        });
    }

    public void flushRevocation(long user) {
        transactions.execute(status -> {
            Map<String,Object> row = lockSync(user);
            if (row != null && Boolean.TRUE.equals(row.get("revoke_pending"))) {
                if (callback(row, user, 0, "revoke")) {
                    jdbc.update("UPDATE recommendation_source_sync SET revoke_pending=FALSE WHERE instance_id=? AND user_id=?", instance(), user);
                } else {
                    throw new SyncConflict();
                }
            }
            return null;
        });
    }

    private boolean callback(Map<String,Object> row, long user, long store, String operation) {
        String client = (String) row.get("client_id");
        try {
            return sender.consentCallback(client, properties.getClientSecrets().get(client), Map.of(
                    "buyer_id", row.get("buyer_id"), "source_instance_id", instance(), "external_user_id", Long.toString(user),
                    "operation", operation, "store_id", Long.toString(store)), operation);
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            return false;
        }
    }

    public Long lockConsent(long user, long store) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Source consent lock requires a transaction");
        }
        Map<String,Object> account = lockAccount(user);
        Map<String,Object> sync = lockSync(user);
        if (sync != null && Boolean.TRUE.equals(sync.get("active")) && !sameAccount(account, sync)) {
            fenceAccount(user);
            return null;
        }
        if (sync == null || !Boolean.TRUE.equals(sync.get("active")) || Boolean.TRUE.equals(sync.get("revoke_pending"))
                || !callback(sync, user, store, "check")) return null;
        List<Long> revisions = jdbc.query("SELECT revision,consent_active,policy_version "
                        + "FROM recommendation_source_consent "
                        + "WHERE instance_id=? AND user_id=? AND store_id=? FOR UPDATE",
                (row, index) -> row.getBoolean(2) && POLICY.equals(row.getString(3))
                        ? row.getLong(1) : null, instance(), user, store);
        return revisions.isEmpty() ? null : revisions.get(0);
    }

    public Long resolveStore(long merchantUser) {
        List<Long> stores = jdbc.queryForList("SELECT id FROM `hm-social`.shop WHERE user_id=? LIMIT 2",
                Long.class, merchantUser);
        return stores.size() == 1 ? stores.get(0) : null;
    }

    public void enqueue(long user, long store, long item, long revision, long merchantUser) {
        enqueue(user, store, item, revision, merchantUser, java.util.Collections.emptyMap());
    }

    public void enqueue(long user, long store, long item, long revision, long merchantUser, Map<String,?> attributes) {
        Long current = lockConsent(user, store);
        if (current == null || current != revision) throw new IllegalStateException("Source consent changed");
        if (!Long.valueOf(store).equals(resolveStore(merchantUser))) throw new IllegalStateException("Ambiguous source store");
        Map<String, Object> payload = new LinkedHashMap<>();
        String eventId = "browse-" + UUID.randomUUID();
        payload.put("event_id", eventId);
        payload.put("external_user_id", Long.toString(user));
        payload.put("store_id", Long.toString(store));
        payload.put("product_id", Long.toString(item));
        payload.put("type", "ITEM_VIEW");
        payload.put("occurred_at", Instant.now().toString());
        payload.put("source_version", "browse-v1-consent-" + revision);
        Map<String,String> allowed = new LinkedHashMap<>();
        if (attributes != null) {
            for (String name : List.of("category", "brand")) {
                Object candidate = attributes.get(name);
                if (!(candidate instanceof String)) continue;
                String value = (String) candidate;
                if (!value.isBlank() && value.length() <= 64 && value.codePoints().noneMatch(Character::isISOControl)) {
                    allowed.put(name, value.strip());
                }
            }
        }
        payload.put("attributes", allowed);
        try {
            jdbc.update("INSERT INTO recommendation_source_outbox "
                            + "(event_id,instance_id,user_id,store_id,consent_revision,merchant_user_id,payload) VALUES (?,?,?,?,?,?,?)",
                    eventId, instance(), user, store, revision, merchantUser, mapper.writeValueAsString(payload));
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IllegalStateException("Cannot encode source event");
        }
    }

    public void relay() {
        for (Long user : jdbc.queryForList("SELECT user_id FROM recommendation_source_sync WHERE instance_id=? AND revoke_pending=TRUE LIMIT 20", Long.class, instance())) {
            try { flushRevocation(user); } catch (SyncConflict unavailable) { }
        }
        List<String> due = jdbc.query("SELECT event_id FROM recommendation_source_outbox "
                        + "WHERE instance_id=? AND state='PENDING' AND next_attempt_at<=CURRENT_TIMESTAMP(6) "
                        + "ORDER BY next_attempt_at,event_id LIMIT 20",
                (row, index) -> row.getString(1), instance());
        for (String eventId : due) deliver(eventId);
    }

    public void deliver(String eventId) {
        List<long[]> scopes = jdbc.query("SELECT user_id,store_id FROM recommendation_source_outbox "
                        + "WHERE instance_id=? AND event_id=? AND state='PENDING'",
                (row, index) -> new long[]{row.getLong(1), row.getLong(2)}, instance(), eventId);
        if (scopes.isEmpty()) return;
        long user = scopes.get(0)[0];
        long store = scopes.get(0)[1];
        transactions.execute(status -> {
            Long revision = lockConsent(user, store);
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM recommendation_source_outbox "
                    + "WHERE instance_id=? AND event_id=? AND state='PENDING' "
                    + "AND next_attempt_at<=CURRENT_TIMESTAMP(6) FOR UPDATE", instance(), eventId);
            if (rows.isEmpty()) return null;
            Map<String, Object> row = rows.get(0);
            String result = "CANCELLED";
            int attempts = ((Number) row.get("attempts")).intValue();
            Instant created = ((Timestamp) row.get("created_at")).toInstant();
            if (revision != null && revision == ((Number) row.get("consent_revision")).longValue()
                    && Long.valueOf(store).equals(resolveStore(((Number) row.get("merchant_user_id")).longValue()))
                    && Instant.now().isBefore(created.plusSeconds(86400))) {
                try {
                    result = sender.send((String) row.get("payload"));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    result = "RETRY";
                } catch (Exception unavailable) {
                    result = "RETRY";
                }
            }
            long delay = Math.min(3600L, 5L << Math.min(attempts, 10));
            boolean retry = "RETRY".equals(result);
            jdbc.update("UPDATE recommendation_source_outbox SET state=?,attempts=attempts+1,"
                            + "next_attempt_at=?,payload=? WHERE event_id=? AND instance_id=?",
                    retry ? "PENDING" : result, Timestamp.from(Instant.now().plusSeconds(delay)),
                    retry ? row.get("payload") : "", eventId, instance());
            return null;
        });
    }
}
