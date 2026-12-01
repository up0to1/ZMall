package com.hmall.social.governance;
import com.hmall.api.client.*;
import com.hmall.common.utils.UserContext;
import com.hmall.common.exception.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.*;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;
class GovernanceServiceTest {
 JdbcTemplate jdbc; MerchantAccountClient accounts; GovernanceService service;
 MerchantReferenceClient.Item items; MerchantReferenceClient.Trade trades; MerchantReferenceClient.Pay pays;
 @BeforeEach void setup(){
  jdbc=mock(JdbcTemplate.class);accounts=mock(MerchantAccountClient.class);
  items=mock(MerchantReferenceClient.Item.class);trades=mock(MerchantReferenceClient.Trade.class);pays=mock(MerchantReferenceClient.Pay.class);
  TransactionTemplate tx=new TransactionTemplate(mock(org.springframework.transaction.PlatformTransactionManager.class));
  service=new GovernanceService(jdbc,tx,accounts,items,trades,pays);UserContext.setUser(3L);when(accounts.role(3L)).thenReturn(3);
 }
 @AfterEach void clean(){UserContext.removeUser();}
 GovernanceService.Form form(long version){GovernanceService.Form f=new GovernanceService.Form();f.setVersion(version);return f;}
 @Test void unknownRoleCannotListPlatformData(){when(accounts.role(3L)).thenReturn(null);assertThrows(ForbiddenException.class,()->service.applications(1,20));verifyNoInteractions(jdbc);}
 @Test void ordinaryUserCannotReview(){when(accounts.role(3L)).thenReturn(1);assertThrows(ForbiddenException.class,()->service.approve(10L,form(1)));verifyNoInteractions(jdbc);}
 @Test void staleApprovalVersionCannotConvert(){when(jdbc.queryForMap(anyString(),eq(10L))).thenReturn(Map.of("state","PENDING","version",2L));assertThrows(BadRequestException.class,()->service.approve(10L,form(1)));verify(accounts,never()).convert(anyLong());}
 @Test void approvedRetryDoesNotActivateFrozenShop(){when(jdbc.queryForMap(anyString(),eq(10L))).thenReturn(Map.of("state","APPROVED","version",1L));service.approve(10L,form(1));verify(accounts,never()).convert(anyLong());verify(jdbc,never()).update(startsWith("UPDATE shop_governance"),eq(10L));}
 @Test void conversionFailureKeepsDurableApprovingForRetry(){when(jdbc.queryForMap(anyString(),eq(10L))).thenReturn(Map.of("state","APPROVING","version",1L));doThrow(new IllegalStateException("offline")).when(accounts).convert(10L);assertThrows(IllegalStateException.class,()->service.approve(10L,form(1)));verify(jdbc,never()).update(startsWith("UPDATE shop_governance"),eq(10L));}
 @Test void emptyShopDeletesAfterAllServicesReturnZero(){
  when(jdbc.queryForMap(anyString(),eq(10L))).thenReturn(Map.of("state","FROZEN"));
  when(items.count(10L)).thenReturn(0L);when(trades.count(10L)).thenReturn(0L);when(pays.count(10L)).thenReturn(0L);when(accounts.references(10L)).thenReturn(0L);
  when(jdbc.queryForObject(anyString(),eq(Long.class),eq(10L),eq(10L))).thenReturn(0L);
  when(jdbc.update(startsWith("UPDATE shop_governance SET state='DELETED'"),eq(10L))).thenReturn(1);
  when(jdbc.update(startsWith("DELETE FROM shop WHERE"),eq(10L),eq(10L))).thenReturn(1);
  when(jdbc.update(contains("SET role=1,authority_version=authority_version+1"),eq(10L))).thenReturn(1);
  service.delete(10L);
  verify(jdbc).update(contains("SET role=1,authority_version=authority_version+1"),eq(10L));
  verify(jdbc).update(startsWith("DELETE FROM shop WHERE"),eq(10L),eq(10L));
 }
 @Test void referencedShopIsNeverDeleted(){
  when(jdbc.queryForMap(anyString(),eq(10L))).thenReturn(Map.of("state","ACTIVE"));
  when(items.count(10L)).thenReturn(1L);when(trades.count(10L)).thenReturn(0L);when(pays.count(10L)).thenReturn(0L);when(accounts.references(10L)).thenReturn(0L);
  assertThrows(BadRequestException.class,()->service.delete(10L));
  verify(jdbc,never()).update(startsWith("DELETE FROM shop WHERE"),eq(10L),eq(10L));
 }
 @Test void dependencyFailureRefusesDeletion(){when(jdbc.queryForMap(anyString(),eq(10L))).thenReturn(Map.of("state","FROZEN"));when(items.count(10L)).thenThrow(new IllegalStateException("offline"));assertThrows(BadRequestException.class,()->service.delete(10L));verify(jdbc,never()).update(startsWith("DELETE FROM shop WHERE"),eq(10L),eq(10L));}
}
