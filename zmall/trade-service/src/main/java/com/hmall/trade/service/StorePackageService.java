package com.hmall.trade.service;

import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.utils.UserContext;
import com.hmall.trade.domain.po.Order;
import com.hmall.trade.domain.po.OrderDetail;
import com.hmall.trade.domain.dto.ShipOrderDTO;
import com.hmall.trade.mapper.OrderMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
import java.util.stream.Collectors;

/** Locks parent before creating or changing durable store fulfillment snapshots. */
@Service
@RequiredArgsConstructor
public class StorePackageService {
 private static final String PACKAGE_SUMMARY = "SELECT id,order_id AS orderId,merchant_id AS merchantId,"
         + "status,paid_amount AS paidAmount,refunded_amount AS refundedAmount,"
         + "logistics_company AS logisticsCompany,logistics_number AS logisticsNumber FROM order_store_package";
 @org.springframework.beans.factory.annotation.Autowired(required=false)
 private SalesFactLedger salesFacts;
 @org.springframework.beans.factory.annotation.Autowired
 @org.springframework.context.annotation.Lazy
 private IOrderService orderService;
 @org.springframework.beans.factory.annotation.Autowired
 private LegacyStockReleaseService legacyStockRelease;
 private final WalletOrderRefundService wallet;
 private final com.hmall.api.client.ItemClient items;
 private final JdbcTemplate jdbc;
 private final OrderMapper orders;
 private final IOrderDetailService details;
 @Transactional(rollbackFor=Exception.class)
 public List<Map<String,Object>> list(Long orderId, boolean merchant) {
  Order order=lock(orderId);
  authorize(order,merchant);
  initialize(order);
  List<Map<String,Object>> result=jdbc.queryForList(PACKAGE_SUMMARY+" WHERE order_id=?"+(merchant?" AND merchant_id=?":""),merchant?new Object[]{orderId,UserContext.getUser()}:new Object[]{orderId});
  for(Map<String,Object> row:result) {
   row.put("returnCaseFlow",usesReturnCaseFlow(order));
   row.put("items",details.lambdaQuery().eq(OrderDetail::getOrderId,orderId).eq(OrderDetail::getMerchantId,row.get("merchantId")).list());
  }
  addSupportDetails(result, merchant);
  return result;
 }

 /** Orders and their lines come from the buyer-scoped page query. */
 public Map<Long,List<Map<String,Object>>> existingForBuyerPage(Map<Long,List<OrderDetail>> pageLines) {
  if (pageLines.isEmpty()) return Collections.emptyMap();
  String placeholders = String.join(",", Collections.nCopies(pageLines.size(), "?"));
  List<Map<String,Object>> packages = jdbc.queryForList(PACKAGE_SUMMARY
          + " WHERE order_id IN (" + placeholders + ") ORDER BY id", pageLines.keySet().toArray());
  addSupportDetails(packages, false);
  Map<Long,List<Map<String,Object>>> result = new LinkedHashMap<>();
  for (Map<String,Object> parcel : packages) {
   long orderId = ((Number) parcel.get("orderId")).longValue();
   long merchantId = ((Number) parcel.get("merchantId")).longValue();
   parcel.put("items", pageLines.get(orderId).stream()
           .filter(line -> Objects.equals(line.getMerchantId(), merchantId)).collect(Collectors.toList()));
   result.computeIfAbsent(orderId, id -> new ArrayList<>()).add(parcel);
  }
  return result;
 }
 @io.seata.spring.annotation.GlobalTransactional
 @Transactional(rollbackFor=Exception.class)
 public void change(Long orderId, Long packageId, boolean merchant, String action, ShipOrderDTO shipping) {
  changeChecked(orderId, packageId, merchant, action, shipping, null);
 }

 public static String buyerAftersalesAction(int status) {
  if (status == 2) return "refund";
  if (status == 7) return "cancel-return";
  return "";
 }

 @io.seata.spring.annotation.GlobalTransactional
 @Transactional(rollbackFor=Exception.class)
 public void buyerAftersales(Long orderId, Long packageId, String action, int expectedStatus) {
  if (action == null || action.isBlank() || !action.equals(buyerAftersalesAction(expectedStatus)))
   throw new CheckoutException(409,"AFTERSALES_STATE_CHANGED","请刷新本人订单后重试");
  changeChecked(orderId, packageId, false, action, null, expectedStatus);
 }

 private void changeChecked(Long orderId, Long packageId, boolean merchant, String action, ShipOrderDTO shipping,
                            Integer expectedStatus) {
  Order order=lock(orderId);authorize(order,merchant);
  if (expectedStatus == null) initialize(order);
  else if (Integer.valueOf(1).equals(order.getUserDeleted())) throw new ForbiddenException("无权操作订单");
  List<Map<String,Object>> rows=jdbc.queryForList("SELECT * FROM order_store_package WHERE order_id=? AND id=? FOR UPDATE",orderId,packageId);
  if(rows.isEmpty())throw new BadRequestException("包裹不存在");
  Map<String,Object> row=rows.get(0);
  if(merchant&&!UserContext.getUser().equals(((Number)row.get("merchant_id")).longValue()))throw new ForbiddenException("无权操作其他店铺包裹");
  int state=((Number)row.get("status")).intValue(), next;
  if (expectedStatus != null && state != expectedStatus)
   throw new CheckoutException(409,"AFTERSALES_STATE_CHANGED","请刷新本人订单后重试");
  if (usesReturnCaseFlow(order) && ("return".equals(action)
          || ("refund".equals(action) && ReturnCaseService.SHIPPED.contains(state)))) {
   throw new CheckoutException(409,"RETURN_CASE_REQUIRED","已发货包裹请通过回寄售后办理");
  }
  if (action != null && Set.of("refund", "return", "approve-return", "cancel-return", "reject-return").contains(action)
          && !jdbc.queryForList("SELECT id FROM order_return_case WHERE package_id=? "
          + "AND status NOT IN ('CANCELLED','REJECTED') LIMIT 1", Long.class, packageId).isEmpty()) {
   throw new CheckoutException(409,"RETURN_CASE_EXISTS","请在回寄售后单中继续处理");
  }
  if ("refund".equals(action) || ("approve-return".equals(action) && merchant)) {
   if (state==5) return;
   boolean unshipped=state==2;
   if ("approve-return".equals(action) ? state!=7 : (merchant ? state!=2 && state!=3 && state!=4 : state!=2)) throw new BadRequestException("包裹状态不允许退款");
   long owner=((Number)row.get("merchant_id")).longValue();
   int amount=Math.toIntExact(((Number)row.get("paid_amount")).longValue());
   wallet.refund(order,UserContext.getUser(),amount,"order:"+orderId+":package:"+packageId);
   resolveRefundInventory(order, packageId, owner, unshipped);
   jdbc.update("UPDATE order_store_package SET status=5,refunded_amount=paid_amount WHERE id=?",packageId);
   insertEvent(packageId, UserContext.getUser(), merchant ? "MERCHANT" : "BUYER", action, null);
   if (aggregate(orderId) == 5 && order.getCouponId() != null) {
    orderService.releaseOrderCouponAfterFullRefund(order);
   }
   return;
  }
  if("ship".equals(action)&&merchant){next=3;if(state==3)return;if(state!=2)throw new BadRequestException("包裹状态不允许发货");}
  else if("confirm".equals(action)&&!merchant){next=4;if(state==4)return;if(state!=3&&state!=8)throw new BadRequestException("包裹尚未发货");}
  else if("return".equals(action)&&!merchant){next=7;if(state!=3&&state!=8)throw new BadRequestException("包裹状态不允许退货");}
  else if("cancel-return".equals(action)&&!merchant){next=3;if(state!=7)throw new BadRequestException("包裹不在退货审核中");}
  else if("reject-return".equals(action)&&merchant){next=8;if(state!=7)throw new BadRequestException("包裹不在退货审核中");}
  else throw new BadRequestException("不支持的包裹操作");
  jdbc.update("UPDATE order_store_package SET status=?,logistics_company=COALESCE(?,logistics_company),logistics_number=COALESCE(?,logistics_number) WHERE id=?",next,shipping==null?null:shipping.getLogisticsCompany(),shipping==null?null:shipping.getLogisticsNumber(),packageId);
  insertEvent(packageId, UserContext.getUser(), merchant ? "MERCHANT" : "BUYER", action, null);
  aggregate(orderId);
 }

 private void addSupportDetails(List<Map<String,Object>> parcels, boolean merchant) {
  if (parcels.isEmpty()) return;
  Object[] ids = parcels.stream().map(parcel -> parcel.get("id")).toArray();
  String filter = " WHERE package_id IN (" + String.join(",", Collections.nCopies(ids.length, "?")) + ")";
  var events = jdbc.queryForList("SELECT package_id,action,detail,created_at AS createdAt FROM order_package_event"
          + filter + " ORDER BY id", ids).stream()
          .collect(Collectors.groupingBy(row -> ((Number) row.get("package_id")).longValue()));
  var cases = jdbc.queryForList("SELECT CAST(id AS CHAR) AS id,package_id,kind,status,resolution,description,"
          + (merchant ? "NULL" : "evidence") + " AS evidence FROM order_dispute"
          + filter + " ORDER BY order_dispute.id", ids);
  ComplaintService.attachSteps(jdbc,cases,merchant);
  var disputes = cases.stream()
          .collect(Collectors.groupingBy(row -> ((Number) row.get("package_id")).longValue()));
  for (Map<String,Object> parcel : parcels) {
   long id = ((Number) parcel.get("id")).longValue();
   parcel.put("events", events.getOrDefault(id, Collections.emptyList()));
   parcel.put("disputes", disputes.getOrDefault(id, Collections.emptyList()));
  }
 }

 @Transactional(rollbackFor=Exception.class)
 public void track(Long orderId, Long packageId, String status) {
  Order order = lock(orderId);
  authorize(order, true);
  Long actor = UserContext.getUser();
  var statuses = jdbc.queryForList("SELECT status FROM order_store_package WHERE order_id=? AND id=? AND merchant_id=?",
          Integer.class, orderId, packageId, actor);
  if (statuses.size() != 1 || !Set.of(3, 4, 6, 7, 8).contains(statuses.get(0))) {
   throw new BadRequestException("仅本店已发货包裹可登记物流");
  }
  var previous = jdbc.queryForList("SELECT action FROM order_package_event WHERE package_id=? "
          + "AND action IN ('transit','out-for-delivery','delivered','delivery-exception') ORDER BY id DESC LIMIT 1",
          String.class, packageId);
  if (!previous.isEmpty() && status.equals(previous.get(0))) return;
  if (previous.contains("delivered")) throw new BadRequestException("包裹已登记签收");
  insertEvent(packageId, actor, "MERCHANT", status, null);
 }

 @Transactional(rollbackFor=Exception.class)
 public void submitDispute(Long orderId, Long packageId, String kind, String description, String evidence) {
  Order order = lock(orderId);
  authorize(order, false);
  var statuses = jdbc.queryForList("SELECT status FROM order_store_package WHERE order_id=? AND id=?",
          Integer.class, orderId, packageId);
  if (statuses.size() != 1 || Integer.valueOf(1).equals(order.getUserDeleted()) ||
          Set.of(1, 9).contains(statuses.get(0))) {
   throw new BadRequestException("仅已付款的本人包裹可发起申诉");
  }
  Long actor = UserContext.getUser();
  int inserted = jdbc.update("INSERT IGNORE INTO order_dispute(package_id,buyer_id,kind,description,evidence) VALUES(?,?,?,?,?)",
          packageId, actor, kind, description, evidence);
  if (inserted == 0) throw new BadRequestException("此包裹已提交同类申诉");
  insertEvent(packageId, actor, "BUYER", "dispute-open", kind);
 }

 @Transactional(rollbackFor=Exception.class)
 public void resolveDispute(Long disputeId, Long actor, String resolution) {
  var parcels = jdbc.queryForList("SELECT package_id FROM order_dispute WHERE id=? AND status='OPEN' AND kind='delivery' FOR UPDATE",
          Long.class, disputeId);
  if (parcels.size() != 1 || !jdbc.queryForList("SELECT revision FROM order_dispute_step WHERE dispute_id=? LIMIT 1 FOR UPDATE",
          Integer.class, disputeId).isEmpty()) throw new BadRequestException("请在投诉管理中核对最新进度");
  jdbc.update("UPDATE order_dispute SET status='CLOSED',resolution=?,resolved_at=NOW(6) WHERE id=?",
          resolution, disputeId);
  insertEvent(parcels.get(0), actor, "PLATFORM", "dispute-close", null);
 }

 private void insertEvent(Long packageId, Long actor, String actorType, String action, String detail) {
  jdbc.update("INSERT INTO order_package_event(package_id,actor_id,actor_type,action,detail) VALUES(?,?,?,?,?)",
          packageId, actor, actorType, action, detail);
 }

 private void authorizeReturn(Long orderId, long owner) {
  // The parent lock already serializes approvals. Seata AT rejects no-op primary key updates.
  if (jdbc.queryForList("SELECT order_id FROM inventory_return_authorization WHERE order_id=? AND merchant_id=?",
          Long.class, orderId, owner).isEmpty()) {
   jdbc.update("INSERT INTO inventory_return_authorization(order_id,merchant_id,global_xid) VALUES(?,?,?)",
           orderId, owner, io.seata.core.context.RootContext.getXID());
  }
 }
 private int aggregate(Long orderId){
  List<Integer> states=jdbc.queryForList("SELECT status FROM order_store_package WHERE order_id=?",Integer.class,orderId);
  int aggregate=aggregateStatus(states);
  jdbc.update("UPDATE `order` SET status=CASE WHEN status=6 AND ?=4 THEN 6 ELSE ? END,consign_time=CASE WHEN ?=3 THEN COALESCE(consign_time,NOW()) ELSE consign_time END,end_time=CASE WHEN ?=4 THEN NOW() ELSE end_time END WHERE id=?",aggregate,aggregate,aggregate,aggregate,orderId);
  return aggregate;
 }
 static int aggregateStatus(List<Integer> states) {
  if(states.isEmpty())throw new IllegalArgumentException("缺少包裹");
  return states.stream().allMatch(s->s==5)?5:states.stream().allMatch(s->s==4||s==5||s==6)?4:states.stream().anyMatch(s->s==3||s==4||s==6||s==7||s==8)?3:2;
 }
 private void resolveRefundInventory(Order order, Long packageId, long owner, boolean unshipped) {
  Long orderId=order.getId();
  if(!order.usesSkuInventory() && (order.getOrderType()==null || order.getOrderType()==1)){
   legacyStockRelease.release(order,packageId,owner);
   return;
  }
  List<OrderDetail> all=details.lambdaQuery().eq(OrderDetail::getOrderId,orderId).list();
  if(!order.usesSkuInventory()){
   items.restoreStock(all.stream().filter(row->Objects.equals(row.getMerchantId(),owner))
           .map(row->new com.hmall.api.dto.OrderDetailDTO().setItemId(row.getItemId()).setNum(row.getNum())).collect(Collectors.toList()));
   return;
  }
  if(unshipped && salesFacts!=null)salesFacts.reversePackage(orderId,owner,packageId);
  var snapshots=jdbc.queryForList("SELECT deduct_payload FROM sku_order_inventory WHERE order_id=?",String.class,orderId);
  var command=verifiedPackage(orderId,owner,all,snapshots);
  if(command==null){
   legacyStockRelease.holdUnverifiedPackage(order,packageId,owner);
   return;
  }
  if(!unshipped){authorizeReturn(orderId,owner);return;}
  command.setOriginalOperationKey(command.getOperationKey());command.setOperationKey("restore:package:"+packageId);
  command.setOperationType("RESTORE");command.setExpectedRevisions(null);command.setMerchantId(null);
  String reason="PACKAGE_REFUND:"+packageId;
  if(jdbc.queryForList("SELECT id FROM inventory_recovery_task WHERE order_id=? AND reason=?",Long.class,orderId,reason).isEmpty()){
   try{
    jdbc.update("INSERT INTO inventory_recovery_task(order_id,reason,operation_key,payload,status,global_xid) VALUES(?,?,?,?,'PENDING',?)",
            orderId,reason,command.getOperationKey(),new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(command),io.seata.core.context.RootContext.getXID());
   }catch(com.fasterxml.jackson.core.JsonProcessingException error){throw new IllegalStateException(error);}
  }
 }

 static com.hmall.api.dto.InventoryCommandDTO verifiedPackage(long orderId,long owner,List<OrderDetail> details,List<String> snapshots){
  if(snapshots.size()!=1 || snapshots.get(0)==null || details.isEmpty())return null;
  com.hmall.api.dto.InventoryCommandDTO command;
  try{command=new com.fasterxml.jackson.databind.ObjectMapper().readValue(snapshots.get(0),com.hmall.api.dto.InventoryCommandDTO.class);}
  catch(com.fasterxml.jackson.core.JsonProcessingException invalid){return null;}
  if(command==null || !"DEDUCT".equals(command.getOperationType()) || !("order:"+orderId).equals(command.getOperationKey())
          || command.getLines()==null || command.getLines().size()!=details.size())return null;
  Map<Long,OrderDetail> unmatched=new HashMap<>();
  for(OrderDetail row:details){
   if(row.getMerchantId()==null || row.getSkuId()==null || row.getSkuId()<=0 || row.getItemId()==null || row.getItemId()<=0
           || row.getNum()==null || row.getNum()<=0 || unmatched.put(row.getSkuId(),row)!=null)return null;
  }
  var owned=new ArrayList<com.hmall.api.dto.InventoryCommandLineDTO>();
  for(var line:command.getLines()){
   if(line==null)return null;
   OrderDetail row=unmatched.remove(line.getSkuId());
   if(row==null || !row.getItemId().equals(line.getItemId()) || !row.getNum().equals(line.getNum())
           || !(orderId+":"+row.getSkuId()).equals(line.getOrderLineRef()))return null;
   if(Objects.equals(row.getMerchantId(),owner))owned.add(line);
  }
  if(!unmatched.isEmpty() || owned.isEmpty())return null;
  command.setLines(owned);
  return command;
 }

 @io.seata.spring.annotation.GlobalTransactional
 @Transactional(rollbackFor=Exception.class)
 public boolean routeLegacy(Long orderId,boolean merchant,String action,ShipOrderDTO shipping){
  Order order=lock(orderId);
  if(Integer.valueOf(2).equals(order.getOrderType()))return false;
  List<Map<String,Object>> visible=list(orderId,merchant);
  if(visible.size()!=1)throw new BadRequestException("请按店铺包裹独立操作");
  change(orderId,((Number)visible.get(0).get("id")).longValue(),merchant,action,shipping);
  return true;
 }
 @Transactional(rollbackFor=Exception.class)
 public void rejectPackageCancellation(Long orderId){
  jdbc.queryForList("SELECT id FROM `order` WHERE id=? FOR UPDATE",Long.class,orderId);
  if(!jdbc.queryForList("SELECT id FROM order_store_package WHERE order_id=? AND status NOT IN (1,9)",Long.class,orderId).isEmpty())throw new BadRequestException("请按店铺包裹申请退款");
 }
 private Order lock(Long id){
  if(UserContext.getUser()==null)throw new ForbiddenException("请先登录");
  List<Long> found=jdbc.queryForList("SELECT id FROM `order` WHERE id=? FOR UPDATE",Long.class,id);
  if(found.isEmpty())throw new BadRequestException("订单不存在");return orders.selectById(id);
 }
 private void authorize(Order o,boolean merchant){
  Long actor = UserContext.getUser();
  if (actor == null || actor <= 0) throw new ForbiddenException("无权操作订单");
  if(!merchant){if(!actor.equals(o.getUserId()))throw new ForbiddenException("无权操作订单");return;}
  List<OrderDetail> lines=details.lambdaQuery().eq(OrderDetail::getOrderId,o.getId()).list();
  if(lines.stream().noneMatch(d->actor.equals(d.getMerchantId())))throw new ForbiddenException("无权操作订单");
 }

 static boolean usesReturnCaseFlow(Order order) {
  return order.getOrderType() == null || order.getOrderType() == 1;
 }

 ReturnPackage returnPackage(long orderId, long packageId, boolean merchant, boolean forUpdate) {
  Long actor=UserContext.getUser();
  if(actor==null || actor<=0 || orderId<=0 || packageId<=0)throw new ForbiddenException("无权访问该售后包裹");
  Order order=forUpdate?lock(orderId):orders.selectById(orderId);
  if(order==null || (!merchant && (!actor.equals(order.getUserId()) || Integer.valueOf(1).equals(order.getUserDeleted()))))
   throw new ForbiddenException("无权访问该售后包裹");
  var targets=jdbc.query("SELECT merchant_id,status,paid_amount,refunded_amount FROM order_store_package "
          + "WHERE order_id=? AND id=?" + (forUpdate?" FOR UPDATE":""),
          (row,index)->new ReturnPackage(order,packageId,row.getLong("merchant_id"),row.getInt("status"),
                  row.getLong("paid_amount"),row.getLong("refunded_amount")),orderId,packageId);
  if(targets.size()!=1 || (merchant && actor!=targets.get(0).merchantId))throw new ForbiddenException("无权访问该售后包裹");
  return targets.get(0);
 }

 void recordReceiptRefund(ReturnPackage target,long amount,boolean fullyReturned) {
  long newRefunded=Math.addExact(target.refundedMinor,amount);
  if (amount<0 || newRefunded>target.paidMinor || (fullyReturned && newRefunded!=target.paidMinor)) {
   throw new CheckoutException(409,"RETURN_REFUND_EVIDENCE_CHANGED","包裹实付或已退金额需要核对");
  }
  if(amount==0 && !fullyReturned)return;
  int next=fullyReturned?5:target.status;
  int changed=jdbc.update("UPDATE order_store_package SET refunded_amount=?,status=? WHERE id=? AND order_id=? "
          + "AND refunded_amount=? AND status=?",newRefunded,next,target.id,target.order.getId(),target.refundedMinor,target.status);
  if(changed!=1)throw new CheckoutException(409,"RETURN_PACKAGE_STATE","包裹状态已变更");
  if(fullyReturned && aggregate(target.order.getId())==5 && target.order.getCouponId()!=null) {
   orderService.releaseOrderCouponAfterFullRefund(target.order);
  }
 }

 static final class ReturnPackage {
  final Order order;
  final long id;
  final long merchantId;
  final int status;
  final long paidMinor;
  final long refundedMinor;

  ReturnPackage(Order order,long id,long merchantId,int status,long paidMinor,long refundedMinor) {
   this.order=order;
   this.id=id;
   this.merchantId=merchantId;
   this.status=status;
   this.paidMinor=paidMinor;
   this.refundedMinor=refundedMinor;
  }
 }
 private void initialize(Order o){
  boolean unpaidClosed = o.getCloseTime() != null && o.getPayTime() == null && Integer.valueOf(5).equals(o.getStatus());
  if (unpaidClosed) {
   jdbc.update("UPDATE order_store_package SET status=9 WHERE order_id=? AND status=1", o.getId());
  }
  jdbc.update("UPDATE order_store_package SET status=2 WHERE order_id=? AND status=1 AND ?=2",o.getId(),o.getStatus());
  if(Integer.valueOf(2).equals(o.getOrderType()))throw new BadRequestException("优惠券订单没有包裹");
  if(!jdbc.queryForList("SELECT id FROM order_store_package WHERE order_id=?",Long.class,o.getId()).isEmpty())return;
  List<OrderDetail> lines=details.lambdaQuery().eq(OrderDetail::getOrderId,o.getId()).list();
  if(lines.isEmpty()||lines.stream().anyMatch(d->d.getMerchantId()==null))throw new BadRequestException("历史订单缺少店铺快照，需核对");
  Set<Long> owners = lines.stream().map(OrderDetail::getMerchantId).collect(Collectors.toCollection(TreeSet::new));
  List<Map<String,Object>> legacyLogistics = owners.size() == 1 && o.getConsignTime() != null
          ? jdbc.queryForList("SELECT logistics_company,logistics_number FROM order_logistics WHERE order_id=?", o.getId())
          : Collections.emptyList();
  Map<String,Object> shipping = legacyLogistics.size() == 1 ? legacyLogistics.get(0) : Collections.emptyMap();
  for (Long owner : owners) {
   MerchantOrderProfit share=MerchantOrderProfit.allocate(o,lines,0,owner);
   if(share==null)throw new BadRequestException("无法分摊订单金额");
   jdbc.update("INSERT INTO order_store_package(order_id,merchant_id,status,paid_amount,refunded_amount,logistics_company,logistics_number) VALUES(?,?,?,?,?,?,?)",
           o.getId(), owner, unpaidClosed ? 9 : o.getStatus(), share.getSales(),
           !unpaidClosed && Integer.valueOf(5).equals(o.getStatus()) ? share.getSales() : 0,
           shipping.get("logistics_company"), shipping.get("logistics_number"));
  }
 }
}
