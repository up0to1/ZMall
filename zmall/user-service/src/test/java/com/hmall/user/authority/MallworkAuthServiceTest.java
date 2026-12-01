package com.hmall.user.authority;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MallworkAuthServiceTest {
    @org.junit.jupiter.api.BeforeEach void configureClient() { properties.setMallworkClientIds(Set.of("mallwork")); }
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final SourceAuthProperties properties = new SourceAuthProperties();
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
    private final Instant now = Instant.parse("2026-11-10T00:00:00Z");

    private Map<String,Object> account(int role, int status) {
        Map<String,Object> account = new HashMap<>();
        account.put("id", 41L); account.put("username", "merchant");
        account.put("role", role); account.put("status", status);
        account.put("password", encoder.encode("fixture-password"));
        account.put("authority_version", 3L);
        return account;
    }

    @Test void loginUsesSnakeCaseShortTokensAndAbsoluteSevenDays() {
        when(jdbc.queryForList(contains("FROM `user`"), anyString()))
                .thenReturn(Collections.singletonList(account(2, 1)));
        when(jdbc.queryForList(contains("`hm-social`.`shop`"), anyLong()))
                .thenReturn(Collections.singletonList(Map.of("id", "41", "name", "Native shop")));
        MallworkAuthService service = new MallworkAuthService(jdbc, encoder, properties, Clock.fixed(now, ZoneOffset.UTC));
        Map<String,Object> result = service.login("mallwork", "merchant", "fixture-password", true, "browser");
        assertEquals(now.plusSeconds(300).getEpochSecond(), result.get("access_expires_at"));
        assertEquals(now.plusSeconds(604800).getEpochSecond(), result.get("refresh_expires_at"));
        assertEquals("zmall-primary", result.get("source_instance_id"));
        assertEquals(43, result.get("access_token").toString().length());
        assertNotEquals(result.get("access_token"), result.get("refresh_token"));
        assertEquals(1, ((List<?>) result.get("stores")).size());
        assertFalse(result.toString().contains("fixture-password"));
    }

    @Test void unknownRoleAndFrozenAccountCannotLogin() {
        for (Map<String,Object> account : List.of(account(9, 1), account(2, 0))) {
            when(jdbc.queryForList(contains("FROM `user`"), anyString()))
                    .thenReturn(Collections.singletonList(account));
            MallworkAuthService service = new MallworkAuthService(jdbc, encoder, properties, Clock.fixed(now, ZoneOffset.UTC));
            assertThrows(MallworkAuthService.Denied.class,
                    () -> service.login("mallwork", "merchant", "fixture-password", false, "browser"));
        }
        verify(jdbc, never()).update(contains("INSERT"), any(Object[].class));
    }

    @Test void unknownSessionDoesNotRevokeAnything() {
        when(jdbc.queryForList(contains("mallwork_auth_session"), any(Object[].class))).thenReturn(Collections.emptyList());
        MallworkAuthService service = new MallworkAuthService(jdbc, encoder, properties, Clock.fixed(now, ZoneOffset.UTC));
        assertThrows(MallworkAuthService.Denied.class, () -> service.refresh("mallwork", UUID.randomUUID().toString(), "unknown"));
        verify(jdbc, never()).update(contains("revoked"), any(Object[].class));
    }
}
