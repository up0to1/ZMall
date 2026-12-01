package com.hmall.item.controller;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.*;
@RestController
@RequiredArgsConstructor
public class MerchantReferenceController {
 private final JdbcTemplate jdbc;
 private final com.hmall.item.service.IItemService items;
 @PutMapping("/items/internal/governance/{id}/unlist")
 @org.springframework.transaction.annotation.Transactional
 public void unlist(@PathVariable Long id) {
  List<Long> listed=jdbc.queryForList("SELECT id FROM item WHERE creater=? AND status=1 ORDER BY id FOR UPDATE",Long.class,id);
  for(Long productId:listed) {
   var product=new com.hmall.item.domain.po.Item().setId(productId).setStatus(2);
   if(!items.updateById(product))throw new IllegalStateException("商品下架失败");
  }
 }
 @GetMapping("/items/internal/governance/{id}/references")
 public long references(@PathVariable Long id) {
  long count=0;
  List<Map<String,Object>> columns=jdbc.queryForList("SELECT TABLE_NAME,COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND COLUMN_NAME IN ('merchant_id','shop_id','creater')");
  for(Map<String,Object> c:columns){String t=c.get("TABLE_NAME").toString(), col=c.get("COLUMN_NAME").toString();
   if(!t.matches("[A-Za-z0-9_]+")||!col.matches("[A-Za-z0-9_]+"))throw new IllegalStateException("Unsupported reference identifier");
   count+=jdbc.queryForObject("SELECT COUNT(*) FROM `"+t+"` WHERE `"+col+"`=?",Long.class,id);
  }
  
  return count;
 }
}
