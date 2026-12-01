package com.hmall.user.authority;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.*;

@Service
public class MallworkAuthService {
    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;
    private final SourceAuthProperties properties;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public MallworkAuthService(JdbcTemplate jdbc, PasswordEncoder encoder, SourceAuthProperties properties) {
        this(jdbc, encoder, properties, Clock.systemUTC());
    }

    MallworkAuthService(JdbcTemplate jdbc, PasswordEncoder encoder, SourceAuthProperties properties, Clock clock) {
        this.jdbc = jdbc; this.encoder = encoder; this.properties = properties; this.clock = clock;
    }

    @Transactional(noRollbackFor = Denied.class)
    public Map<String,Object> login(String client, String username, String password, boolean remember, String device) {
        require(properties.getMallworkClientIds().contains(client));
        require(username != null && !username.isBlank() && username.length() <= 128
                && password != null && !password.isEmpty() && password.length() <= 1024);
        require(properties.getInstanceId() != null && properties.getInstanceId().matches("[A-Za-z0-9._-]{1,96}"));
        List<Map<String,Object>> accounts = jdbc.queryForList("SELECT id, username, password, status, role, authority_version FROM `user` WHERE username = ? FOR UPDATE", username);
        require(accounts.size() == 1);
        Map<String,Object> account = accounts.get(0);
        require(encoder.matches(password, String.valueOf(account.get("password"))));
        active(account);
        Instant now = clock.instant();
        String sessionId = UUID.randomUUID().toString();
        String access = token(); String refresh = token();
        Instant expiry = now.plusSeconds(604800);
        Instant accessExpiry = now.plusSeconds(300);
        jdbc.update("INSERT INTO mallwork_auth_session (session_id,client_id,source_instance_id,user_id,role,account_version,password_version,access_hash,refresh_hash,access_expires_at,refresh_expires_at,device_label,remember_me,created_at,revoked) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,0)",
                sessionId, client, properties.getInstanceId(), account.get("id"), account.get("role"), account.get("authority_version"),
                hash(String.valueOf(account.get("password"))), hash(access), hash(refresh), databaseTime(accessExpiry), databaseTime(expiry),
                device == null ? "" : device.substring(0, Math.min(128, device.length())), remember, databaseTime(now));
        Map<String,Object> result = principal(sessionId, account, accessExpiry, expiry);
        result.put("access_token", access); result.put("refresh_token", refresh);
        return result;
    }

    @Transactional(noRollbackFor = Denied.class)
    public Map<String,Object> refresh(String client, String sessionId, String refresh) {
        Map<String,Object> session = session(client, sessionId);
        String digest = hashCredential(refresh);
        if (!equal(digest, session.get("refresh_hash"))) {
            List<Map<String,Object>> used = jdbc.queryForList("SELECT token_hash FROM mallwork_auth_used_refresh WHERE session_id = ? AND token_hash = ?", sessionId, digest);
            if (!used.isEmpty()) revokeFamily(sessionId);
            throw new Denied();
        }
        Map<String,Object> account = current(session);
        Instant expiry = instant(session, "refresh_expires_at");
        Instant accessExpiry = clock.instant().plusSeconds(300);
        if (accessExpiry.isAfter(expiry)) accessExpiry = expiry;
        String access = token(); String nextRefresh = token();
        jdbc.update("INSERT INTO mallwork_auth_used_refresh (session_id,token_hash) VALUES (?,?)", sessionId, digest);
        jdbc.update("UPDATE mallwork_auth_session SET access_hash=?,refresh_hash=?,access_expires_at=? WHERE session_id=?",
                hash(access), hash(nextRefresh), databaseTime(accessExpiry), sessionId);
        Map<String,Object> result = principal(sessionId, account, accessExpiry, expiry);
        result.put("access_token", access); result.put("refresh_token", nextRefresh);
        return result;
    }

    @Transactional(noRollbackFor = Denied.class)
    public Map<String,Object> verify(String client, String sessionId, String access) {
        Map<String,Object> session = session(client, sessionId);
        require(equal(hashCredential(access), session.get("access_hash")));
        require(instant(session, "access_expires_at").isAfter(clock.instant()));
        return principal(sessionId, current(session), instant(session, "access_expires_at"), instant(session, "refresh_expires_at"));
    }

    @Transactional(noRollbackFor = Denied.class)
    public Map<String,Object> revoke(String client, String sessionId, String access) {
        Map<String,Object> session = session(client, sessionId);
        require(equal(hashCredential(access), session.get("access_hash")));
        revokeFamily(sessionId);
        return Collections.singletonMap("revoked", true);
    }

    private Map<String,Object> session(String client, String sessionId) {
        require(properties.getMallworkClientIds().contains(client));
        require(sessionId != null && sessionId.matches("[0-9a-f-]{36}"));
        List<Map<String,Object>> rows = jdbc.queryForList("SELECT * FROM mallwork_auth_session WHERE session_id = ? AND client_id = ? AND source_instance_id = ? FOR UPDATE", sessionId, client, properties.getInstanceId());
        require(rows.size() == 1);
        Map<String,Object> row = rows.get(0);
        require(((Number) row.get("revoked")).intValue() == 0);
        require(instant(row, "refresh_expires_at").isAfter(clock.instant()));
        return row;
    }

    private Map<String,Object> current(Map<String,Object> session) {
        List<Map<String,Object>> accounts = jdbc.queryForList("SELECT id,username,password,status,role,authority_version FROM `user` WHERE id = ? FOR UPDATE", session.get("user_id"));
        try {
            require(accounts.size() == 1);
            Map<String,Object> account = accounts.get(0);
            active(account);
            require(((Number) account.get("role")).intValue() == ((Number) session.get("role")).intValue());
            require(((Number) account.get("authority_version")).longValue() == ((Number) session.get("account_version")).longValue());
            require(equal(hash(String.valueOf(account.get("password"))), session.get("password_version")));
            return account;
        } catch (Denied denied) {
            revokeFamily(String.valueOf(session.get("session_id")));
            throw denied;
        }
    }

    private void active(Map<String,Object> account) {
        require(account.get("role") instanceof Number && account.get("status") instanceof Number
                && account.get("authority_version") instanceof Number && ((Number)account.get("authority_version")).longValue() > 0);
        int role = ((Number) account.get("role")).intValue();
        require(((Number) account.get("status")).intValue() == 1 && role >= 1 && role <= 3);
    }

    private Map<String,Object> principal(String sessionId, Map<String,Object> account, Instant accessExpiry, Instant expiry) {
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("session_id", sessionId); result.put("access_expires_at", accessExpiry.getEpochSecond());
        result.put("refresh_expires_at", expiry.getEpochSecond()); result.put("source_instance_id", properties.getInstanceId());
        result.put("user", Map.of("id", String.valueOf(account.get("id")), "username", account.get("username"), "role", account.get("role"), "authority_version", account.get("authority_version")));
        result.put("stores", ((Number) account.get("role")).intValue() == 2
                ? jdbc.queryForList("SELECT CAST(s.id AS CHAR) AS id,s.shop_name AS name FROM `hm-social`.`shop` s WHERE s.user_id = ? ORDER BY s.id", account.get("id")) : Collections.emptyList());
        return result;
    }

    @Transactional(noRollbackFor = Denied.class)
    public Map<String,Object> checkoutAddresses(String client, String sessionId, String access) {
        require(properties.getCheckoutAddressClientIds().contains(client));
        Map<String,Object> principal = verify(client, sessionId, access);
        Object userId = ((Map<?,?>)principal.get("user")).get("id");
        return Map.of("addresses", jdbc.queryForList(
                "SELECT CAST(id AS CHAR) AS id, province, city, town, RIGHT(mobile,4) AS phone_suffix, is_default " +
                "FROM address WHERE user_id=? ORDER BY is_default DESC,id", userId));
    }

    private void revokeFamily(String sessionId) {
        jdbc.update("UPDATE mallwork_auth_session SET revoked=1 WHERE session_id=?", sessionId);
    }

    private java.time.LocalDateTime databaseTime(Instant value) { return java.time.LocalDateTime.ofInstant(value,java.time.ZoneOffset.UTC); }
    private Instant instant(Map<String,Object> row, String key) {
        Object value = row.get(key);
        if (value instanceof java.time.LocalDateTime) return ((java.time.LocalDateTime)value).toInstant(java.time.ZoneOffset.UTC);
        return ((Timestamp)value).toLocalDateTime().toInstant(java.time.ZoneOffset.UTC);
    }
    private String token() { byte[] bytes = new byte[32]; random.nextBytes(bytes); return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
    private String hashCredential(String value) { require(value != null && value.length() <= 256 && !value.isEmpty()); return hash(value); }
    private boolean equal(String actual, Object expected) { return expected != null && MessageDigest.isEqual(actual.getBytes(StandardCharsets.US_ASCII), expected.toString().getBytes(StandardCharsets.US_ASCII)); }
    private String hash(String value) {
        try { return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable"); }
    }
    private void require(boolean valid) { if (!valid) throw new Denied(); }
    public static final class Denied extends RuntimeException { public Denied() { super("DELEGATED_AUTH_DENIED"); } }
}
