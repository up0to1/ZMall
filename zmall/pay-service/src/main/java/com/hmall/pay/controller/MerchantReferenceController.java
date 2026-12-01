package com.hmall.pay.controller;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.*;
@RestController
@RequiredArgsConstructor
public class MerchantReferenceController {
 private final JdbcTemplate jdbc;
 @GetMapping("/pay-orders/internal/governance/{id}/references")
 public long references(@PathVariable Long id) {
  long count=0;
  List<Map<String,Object>> columns=jdbc.queryForList("SELECT TABLE_NAME,COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND COLUMN_NAME IN ('merchant_id','shop_id')");
  for(Map<String,Object> c:columns){String t=c.get("TABLE_NAME").toString(), col=c.get("COLUMN_NAME").toString();
   if(!t.matches("[A-Za-z0-9_]+")||!col.matches("[A-Za-z0-9_]+"))throw new IllegalStateException("Unsupported reference identifier");
   count+=jdbc.queryForObject("SELECT COUNT(*) FROM `"+t+"` WHERE `"+col+"`=?",Long.class,id);
  }
  
  return count+jdbc.queryForObject("SELECT COUNT(*) FROM pay_order p WHERE p.biz_user_id=? AND NOT EXISTS "
    +"(SELECT 1 FROM `hm-trade`.`order` o WHERE o.id=p.biz_order_no AND o.user_id=p.biz_user_id)",Long.class,id);
 }
}
