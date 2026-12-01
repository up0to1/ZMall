package com.hmall.user.authority;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.hmall.common.config.JwtProperties;
import com.hmall.common.config.JwtTool;
import com.hmall.user.domain.dto.LoginFormDTO;
import com.hmall.user.domain.po.User;
import com.hmall.user.enums.UserStatus;
import com.hmall.user.mapper.UserMapper;
import com.hmall.user.mapper.UserBalanceLedgerMapper;
import com.hmall.user.service.impl.UserServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.Duration;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;
import static org.junit.jupiter.api.Assertions.*;

class MallworkWebJwtCompatibilityTest {
    @Test void independentWebLoginStillIssuesExistingRoleJwtWithConfiguredLifetime() {
        UserMapper mapper=mock(UserMapper.class); PasswordEncoder encoder=mock(PasswordEncoder.class);
        JwtTool jwt=mock(JwtTool.class); JwtProperties properties=mock(JwtProperties.class);
        UserServiceImpl service=new UserServiceImpl(encoder,mock(UserBalanceLedgerMapper.class),jwt,properties);
        ReflectionTestUtils.setField(service,"baseMapper",mapper);
        when(mapper.selectOne(any(Wrapper.class))).thenReturn(new User().setId(2L).setRole(2).setAuthorityVersion(7L)
                .setUsername("fixture2").setPassword("fixture-hash").setStatus(UserStatus.NORMAL));
        when(encoder.matches("fixture-password","fixture-hash")).thenReturn(true);
        when(properties.getTokenTTL()).thenReturn(Duration.ofMinutes(30));
        when(jwt.createToken(2L,2,Duration.ofMinutes(30))).thenReturn("independent-web-jwt");
        LoginFormDTO request=new LoginFormDTO();request.setUsername("fixture2");request.setPassword("fixture-password");
        assertEquals("independent-web-jwt",service.login(request).getToken());
        verify(jwt).createToken(2L,2,Duration.ofMinutes(30));
        verify(mapper,never()).updateById(any(User.class));
    }
}
