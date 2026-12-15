package com.hmall.user.controller;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import com.hmall.common.exception.ForbiddenException;
@RestController
@RequiredArgsConstructor
@RequestMapping("/users/internal/governance")
public class MerchantAccountController {
 private final JdbcTemplate jdbc;
 @GetMapping("/{id}/references") public Long references(@PathVariable Long id) {
  Long balance=jdbc.queryForObject("SELECT balance FROM `user` WHERE id=?",Long.class,id);
  // Wallet and AI credit accounts belong to the person and survive the merchant role change.
  // Require the recorded balance and payment ownership to reconcile before closing the store.
  Long recorded=jdbc.queryForObject("SELECT COALESCE((SELECT after_balance FROM user_balance_ledger WHERE user_id=? ORDER BY id DESC LIMIT 1),0)",Long.class,id);
  long unknown=jdbc.queryForObject("SELECT COUNT(*) FROM user_balance_ledger l WHERE l.user_id=? AND "
    +"(l.operation_type NOT IN ('OPENING','RECHARGE','CREDIT_PURCHASE','DEBIT','REFUND','FREIGHT_IN') OR "
    +"(l.operation_type IN ('DEBIT','REFUND') AND NOT EXISTS (SELECT 1 FROM `hm-pay`.pay_order p "
    +"JOIN `hm-trade`.`order` o ON o.id=p.biz_order_no WHERE p.id=l.pay_order_id AND p.biz_user_id=l.user_id AND o.user_id=l.user_id)))",Long.class,id);
  return (balance==null||!balance.equals(recorded)?1L:0L)+unknown;
 }

 @GetMapping("/{id}") public Integer role(@PathVariable Long id) {
  return jdbc.queryForObject("SELECT role FROM `user` WHERE id=? AND status=1",Integer.class,id);
 }
 @PutMapping("/{id}/merchant") @Transactional public void convert(@PathVariable Long id) {
  Integer role=jdbc.queryForObject("SELECT role FROM `user` WHERE id=? AND status=1 FOR UPDATE",Integer.class,id);
  if(role!=null && role==2) return;
  if(role==null || role!=1) throw new ForbiddenException("仅普通账号可办理入驻");
  jdbc.update("UPDATE `user` SET role=2, authority_version=authority_version+1 WHERE id=? AND role=1",id);
 }
}
