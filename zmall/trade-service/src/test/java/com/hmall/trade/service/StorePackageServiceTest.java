package com.hmall.trade.service;
import com.hmall.api.client.ItemClient;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.utils.UserContext;
import com.hmall.trade.domain.po.Order;
import com.hmall.trade.mapper.OrderMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StorePackageServiceTest {
 @Test void twoStoresRemainOpenUntilEveryUnrefundedPackageIsReceived(){
  assertEquals(2,StorePackageService.aggregateStatus(List.of(2,2)));
  assertEquals(3,StorePackageService.aggregateStatus(List.of(3,2)));
  assertEquals(3,StorePackageService.aggregateStatus(List.of(4,2)));
  assertEquals(4,StorePackageService.aggregateStatus(List.of(4,4)));
  assertEquals(4,StorePackageService.aggregateStatus(List.of(4,5)));
  assertEquals(5,StorePackageService.aggregateStatus(List.of(5,5)));
 }
 @Test void incompleteOrChangedEvidenceCannotPartiallyRestore(){
  var first=new com.hmall.trade.domain.po.OrderDetail().setItemId(21L).setSkuId(31L).setMerchantId(7L).setNum(2);
  var second=new com.hmall.trade.domain.po.OrderDetail().setItemId(22L).setSkuId(32L).setMerchantId(8L).setNum(1);
  var rows=List.of(first,second);
  String head="{\"operationKey\":\"order:1\",\"operationType\":\"DEDUCT\",\"lines\":[";
  String line="{\"orderLineRef\":\"1:31\",\"itemId\":21,\"skuId\":31,\"num\":2}";
  String other="{\"orderLineRef\":\"1:32\",\"itemId\":22,\"skuId\":32,\"num\":1}";
  String valid=head+line+","+other+"]}";
  var result=StorePackageService.verifiedPackage(1,7,rows,List.of(valid));
  assertNotNull(result);
  assertEquals(1,result.getLines().size());
  assertEquals(31L,result.getLines().get(0).getSkuId());
  for(String invalid:List.of("null","{",head+line+"]}",head+line+","+line+"]}",valid.replace("1:31","2:31"),
          valid.replace("\"num\":2","\"num\":3"),valid.replace("\"itemId\":21","\"itemId\":22"),
          valid.replace("\"skuId\":31","\"skuId\":99"),valid.replace("order:1","order:9"))){
   assertNull(StorePackageService.verifiedPackage(1,7,rows,List.of(invalid)));
  }
  assertNull(StorePackageService.verifiedPackage(1,7,rows,List.of()));
  assertNull(StorePackageService.verifiedPackage(1,7,rows,List.of(valid,valid)));
  assertNull(StorePackageService.verifiedPackage(1,99,rows,List.of(valid)));
 }
 @Test void missingSnapshotRefundsAndClosesWithoutAnyStockCommand(){
  var jdbc=mock(JdbcTemplate.class);
  var mapper=mock(OrderMapper.class);
  var wallet=mock(WalletOrderRefundService.class);
  var items=mock(ItemClient.class);
  var details=mock(IOrderDetailService.class);
  var releases=mock(LegacyStockReleaseService.class);
  var service=new StorePackageService(wallet,items,jdbc,mapper,details);
  org.springframework.test.util.ReflectionTestUtils.setField(service,"legacyStockRelease",releases);
  var order=new Order().setId(1L).setUserId(11L).setInventoryMode("SKU").setOrderType(1).setStatus(2);
  var detail=new com.hmall.trade.domain.po.OrderDetail().setItemId(21L).setSkuId(31L).setMerchantId(7L).setNum(2);
  @SuppressWarnings("unchecked") com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper<com.hmall.trade.domain.po.OrderDetail> query=mock(com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper.class,RETURNS_SELF);
  when(details.lambdaQuery()).thenReturn(query);
  when(query.list()).thenReturn(List.of(detail));
  UserContext.setUser(11L);
  when(mapper.selectById(1L)).thenReturn(order);
  when(jdbc.queryForList(contains("FROM `order`"),eq(Long.class),eq(1L))).thenReturn(List.of(1L));
  when(jdbc.queryForList(contains("SELECT id FROM order_store_package"),eq(Long.class),eq(1L))).thenReturn(List.of(2L));
  when(jdbc.queryForList(contains("SELECT * FROM order_store_package"),eq(1L),eq(2L)))
          .thenReturn(List.of(java.util.Map.of("merchant_id",7L,"paid_amount",200,"status",2)));
  when(jdbc.queryForList(contains("SELECT status FROM order_store_package"),eq(Integer.class),eq(1L))).thenReturn(List.of(5));
  service.change(1L,2L,false,"refund",null);
  verify(wallet).refund(order,11L,200,"order:1:package:2");
  verify(releases).holdUnverifiedPackage(order,2L,7L);
  verify(jdbc).update("UPDATE order_store_package SET status=5,refunded_amount=paid_amount WHERE id=?",2L);
  verifyNoInteractions(items);
 }
 @AfterEach void clear(){UserContext.removeUser();}
 @Test void otherBuyerCannotReadOrInitializePackages(){
  JdbcTemplate jdbc=mock(JdbcTemplate.class);
  OrderMapper orders=mock(OrderMapper.class);
  IOrderDetailService details=mock(IOrderDetailService.class);
  StorePackageService service=new StorePackageService(mock(WalletOrderRefundService.class),mock(ItemClient.class),jdbc,orders,details);
  UserContext.setUser(22L);
  when(jdbc.queryForList("SELECT id FROM `order` WHERE id=? FOR UPDATE",Long.class,1L)).thenReturn(List.of(1L));
  when(orders.selectById(1L)).thenReturn(new Order().setId(1L).setUserId(11L));
  assertThrows(ForbiddenException.class,()->service.list(1L,false));
  verifyNoInteractions(details);
 }
 @Test void anonymousCannotLockOrMutatePackage(){
  JdbcTemplate jdbc=mock(JdbcTemplate.class);
  StorePackageService service=new StorePackageService(mock(WalletOrderRefundService.class),mock(ItemClient.class),jdbc,mock(OrderMapper.class),mock(IOrderDetailService.class));
  assertThrows(ForbiddenException.class,()->service.change(1L,2L,true,"ship",null));
  verifyNoInteractions(jdbc);
 }
}
