package com.hmall.user.authority;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.Collections;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SourceAuthorityProvisioningServiceTest {
    private static final String ACTIVE_USER_LOCK =
            "SELECT status FROM `user` WHERE id = ? FOR UPDATE";

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Test
    void initialBootstrapLocksActiveAccountAndReservesOneTimeStateBeforeGrantingAuthority() {
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), eq(812L))).thenReturn(1);
        when(jdbcTemplate.query(eq("SELECT user_id FROM source_platform_operator WHERE status = 'ACTIVE'"),
                any(RowMapper.class))).thenReturn(Collections.emptyList());
        lenient().doAnswer(invocation -> 1).when(jdbcTemplate).update(anyString(),
                org.mockito.ArgumentMatchers.<Object[]>any());
        SourceAuthorityProvisioningService service =
                new SourceAuthorityProvisioningService(jdbcTemplate, new ObjectMapper());
        service.bootstrapInitialPlatformOperator(812L, "zm-site",
                Collections.singleton("platform.store.governance.read"), "approved-bootstrap-1");

        verify(jdbcTemplate).queryForObject(eq(ACTIVE_USER_LOCK), eq(Integer.class), eq(812L));
        InOrder ordered = inOrder(jdbcTemplate);
        ordered.verify(jdbcTemplate).update(startsWith("INSERT INTO source_platform_bootstrap_state"),
                eq(812L), eq("zm-site"), eq("approved-bootstrap-1"));
        ordered.verify(jdbcTemplate).update(startsWith("INSERT INTO source_platform_operator"),
                eq(812L), eq("approved-bootstrap-1"));
        verify(jdbcTemplate).update(startsWith("INSERT INTO source_platform_capability_grant"),
                eq(812L), eq("zm-site"), eq("platform.store.governance.read"),
                eq("[\"platform_governance\"]"), eq("[\"store_summary\"]"), eq("[]"),
                eq("approved-bootstrap-1"));
        verify(jdbcTemplate).update(startsWith("UPDATE `user` SET authority_version"), eq(812L));
    }
}
