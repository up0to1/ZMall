package com.hmall.user.controller;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import com.hmall.common.exception.ForbiddenException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class MerchantAccountControllerTest {
 @Test void existingMerchantConversionIsIdempotent(){JdbcTemplate jdbc=mock(JdbcTemplate.class);when(jdbc.queryForObject(anyString(),eq(Integer.class),eq(7L))).thenReturn(2);new MerchantAccountController(jdbc).convert(7L);verify(jdbc,never()).update(anyString(),eq(7L));}
 @Test void platformRoleCannotBeConverted(){JdbcTemplate jdbc=mock(JdbcTemplate.class);when(jdbc.queryForObject(anyString(),eq(Integer.class),eq(7L))).thenReturn(3);assertThrows(ForbiddenException.class,()->new MerchantAccountController(jdbc).convert(7L));verify(jdbc,never()).update(anyString(),eq(7L));}
 @Test void unknownRoleCannotBeConverted(){JdbcTemplate jdbc=mock(JdbcTemplate.class);when(jdbc.queryForObject(anyString(),eq(Integer.class),eq(7L))).thenReturn(99);assertThrows(ForbiddenException.class,()->new MerchantAccountController(jdbc).convert(7L));verify(jdbc,never()).update(anyString(),eq(7L));}
 @Test void consumerConversionBumpsAuthorityVersion(){JdbcTemplate jdbc=mock(JdbcTemplate.class);when(jdbc.queryForObject(anyString(),eq(Integer.class),eq(7L))).thenReturn(1);new MerchantAccountController(jdbc).convert(7L);verify(jdbc).update(contains("authority_version=authority_version+1"),eq(7L));}
}
